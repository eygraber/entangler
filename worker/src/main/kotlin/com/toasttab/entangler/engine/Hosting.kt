package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Disk
import com.toasttab.entangler.analyzer.api.KeptTree
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.sha256
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

/** An isolated class loader and the tool halves created inside it on first use, one for each user, which are closed with it. */
internal class Hosted<S : Any>(
    private val loader: URLClassLoader
) {
    /** How many callers are using this now. */
    val users = AtomicInteger()

    /** The count of requests when this was last asked for. */
    @Volatile
    var usedAt = 0L

    private val halves = ConcurrentHashMap<String, ToolHalf<S>>()

    /** What [call] makes of the tool half of [user], which the first call for it makes. */
    fun <T> ask(user: String, call: (ToolHalf<S>) -> T): T =
        within { call(halves.computeIfAbsent(user) { create() }) }

    /** What [call] makes of the tool half of [user], or null when no request has created it. */
    fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): T? =
        halves[user]?.let { half -> within { call(half) } }

    fun close() {
        for (half in halves.values) {
            try {
                (half as? AutoCloseable)?.close()
            } catch (_: Exception) {
            }
        }
        loader.close()
    }

    private fun <T> within(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            return block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    /** The tool half the loader's jars name in `META-INF/services`, which takes the settings the pool is of. */
    @Suppress("UNCHECKED_CAST")
    private fun create(): ToolHalf<S> =
        ServiceLoader.load(ToolHalf::class.java, loader).first() as ToolHalf<S>
}

/**
 * Keeps one isolated class loader per analyzer classpath, each with the tool half its jars name. A loader's parent has the
 * JDK, the tool-half contract and the package of [settings], so analyzers cannot see each other or anything else of the worker.
 * The least recently used loaders beyond a limit are closed once nobody is using them.
 */
internal class Loaders<S : Any>(
    settings: Class<S>
) : ToolPool<S> {
    private val loaders = ConcurrentHashMap<String, Hosted<S>>()
    private val requests = AtomicLong()
    private val parent = SharedParent(listOf(ToolHalf::class.java.packageName, settings.packageName))

    /**
     * The loader of [classpath] under [name], which names the jars as they are now and anything the objects in the loader go on to
     * load themselves. A changed jar has a new name and so a new loader. The caller is using the loader until it calls [release].
     */
    private fun borrow(name: String, classpath: List<Path>): Hosted<S> {
        val request = requests.incrementAndGet()
        return loaders.compute(name) { _, kept ->
            (kept ?: Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), parent)))
                .also {
                    it.users.incrementAndGet()
                    it.usedAt = request
                }
        }!!
    }

    /** Ends one use of [hosted], then closes the least recently used loaders beyond the limit that nobody is using. */
    private fun release(hosted: Hosted<S>) {
        hosted.users.decrementAndGet()
        val excess = loaders.size - LOADER_LIMIT
        if (excess <= 0) {
            return
        }
        val closing = mutableListOf<Hosted<S>>()
        loaders.entries.filter { it.value.users.get() == 0 }.sortedBy { it.value.usedAt }.take(excess).forEach { (name, _) ->
            loaders.computeIfPresent(name) { _, kept -> if (kept.users.get() == 0) null.also { closing += kept } else kept }
        }
        closing.forEach { it.close() }
    }

    override fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T {
        val hosted = borrow(name, classpath)
        try {
            return hosted.ask(user, call)
        } finally {
            release(hosted)
        }
    }

    override fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T> =
        loaders.entries.sortedBy { it.value.usedAt }.mapNotNull { (name, _) ->
            val hosted = loaders.computeIfPresent(name) { _, kept -> kept.also { it.users.incrementAndGet() } } ?: return@mapNotNull null
            try {
                hosted.askCreated(user, call)
            } finally {
                release(hosted)
            }
        }
}

/**
 * The parent of an analyzer's loaders: the JDK's classes and those of the [shared] packages. What one half of an analyzer hands
 * the other must be an object of the class the other reads, so both get the classes of those packages from the worker's own loader.
 */
private class SharedParent(
    shared: List<String>
) : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader
    private val prefixes = shared.map { "$it." }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (prefixes.any { name.startsWith(it) && name.indexOf('.', it.length) < 0 }) worker.loadClass(name) else super.loadClass(name, resolve)
}

private const val LOADER_LIMIT = 2

/**
 * A tree kept for one classpath. It holds the file under analysis at its repo-relative path, so path globs and baselines match the
 * way they do for the real file, and beside it what a run writes or copies in. One caller uses it at a time.
 */
internal class Shadow(
    override val root: Path,
    private val disk: Disk
) : KeptTree {
    val turn = ReentrantLock(true)
    private val written = mutableMapOf<String, String>()

    override lateinit var file: Path
        private set

    /** Puts [content] at [relPath] as the file under analysis. */
    fun open(relPath: String, content: String) {
        file = root.resolve(relPath)
        written.remove(relPath)
        file.parent.createDirectories()
        file.writeText(content)
    }

    /** Puts [text] at [relPath] under the root, unless that is what the last call left there. */
    override fun write(relPath: String, text: String): Path {
        val destination = root.resolve(relPath)
        if (written[relPath] != text) {
            destination.parent.createDirectories()
            destination.writeText(text)
            written[relPath] = text
        }
        return destination
    }

    /** Copies [source] to [relPath] under the root when it exists and has changed, and makes sure nothing is there when it does not. */
    override fun mirror(source: Path, relPath: String): Path? {
        val destination = root.resolve(relPath)
        val stamp = disk.stamp(source)
        val known = written[relPath]
        if (!disk.exists(source)) {
            if (known != null) {
                destination.deleteIfExists()
                written.remove(relPath)
            }
            return null
        }
        if (known != stamp) {
            destination.parent.createDirectories()
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
            written[relPath] = stamp
        }
        return destination
    }

    /**
     * Deletes every file under [directory], relative to the root, but the one under analysis and [kept], which are relative to
     * the root too: a file an earlier run left there that is gone from where it was copied from.
     */
    override fun keep(directory: String, kept: Collection<String>) {
        val staying = kept.toSet()
        val files = runCatching { Files.walk(root.resolve(directory)).use { walk -> walk.filter(Files::isRegularFile).toList() } }
        for (left in files.getOrDefault(emptyList())) {
            val relPath = root.relativize(left).toString()
            if (left != file && relPath !in staying) {
                left.deleteIfExists()
                written.remove(relPath)
            }
        }
    }

    /** Deletes the tree, once whoever is using it is done. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun discard() {
        turn.withLock {
            written.clear()
            root.deleteRecursively()
        }
    }
}

/**
 * Trees that hold content under analysis for analyzers that read files.
 *
 * @param idle how long a kept tree goes unused before it is deleted
 * @param now the clock [idle] is measured by, a reading like [monotonic]'s
 */
internal class Shadows(
    private val base: Path,
    private val disk: Disk,
    idle: Duration,
    now: () -> Duration
) {
    private val counter = AtomicLong()
    private val kept =
        Caffeine.newBuilder().expireAfterAccess(idle).ticker { now().toNanos() }.executor(Runnable::run)
            .removalListener<String, Shadow> { _, shadow, _ -> shadow?.discard() }.build<String, Shadow>()

    /** What [block] makes of a file that holds [content] at [relPath] in a tree of its own, which is deleted afterwards. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun <T> copy(relPath: String, content: String, block: (Path) -> T): T {
        val root = base.resolve("shadow/${ProcessHandle.current().pid()}-${counter.incrementAndGet()}")
        val file = root.resolve(relPath)
        try {
            file.parent.createDirectories()
            file.writeText(content)
            return block(file)
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * What [block] makes of the tree kept for [key], with [content] in it at [relPath]. Callers take turns at a tree. It outlives
     * the use: only the file under analysis is removed afterwards, and files that are already right are left alone.
     */
    fun <T> kept(key: String, relPath: String, content: String, block: (Shadow) -> T): T {
        val shadow = kept.get(key) { Shadow(base.resolve("shadow/${ProcessHandle.current().pid()}-${sha256(key).take(16)}"), disk) }
        return shadow.turn.withLock {
            shadow.open(relPath, content)
            try {
                block(shadow)
            } finally {
                shadow.file.deleteIfExists()
            }
        }
    }

    /** Deletes the tree kept for [key], unless someone is using it. */
    fun release(key: String) {
        val shadow = kept.getIfPresent(key) ?: return
        if (shadow.turn.tryLock()) {
            try {
                kept.invalidate(key)
            } finally {
                shadow.turn.unlock()
            }
        }
    }

    /** Deletes the kept trees that have gone unused for the idle time. */
    fun trim() {
        kept.cleanUp()
    }

    /** Deletes every tree an earlier worker left behind. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clear() {
        base.resolve("shadow").deleteRecursively()
    }
}
