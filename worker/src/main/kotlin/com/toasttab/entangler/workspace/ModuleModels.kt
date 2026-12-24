package com.toasttab.entangler.workspace

import com.toasttab.entangler.Fresh
import com.toasttab.entangler.sha256
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

/** What lint needs to know from an Android module's manifest. */
internal class ManifestFacts(val packageName: String, val minSdk: String, val targetSdk: String, val merged: Path?)

/** Lint settings as the build wrote them into the module's lint model. */
internal class LintOptions(val disabled: List<String>, val warningsAsErrors: Boolean, val severities: Map<String, String>)

/**
 * What a module's sources compile against, read from the lint model the Android Gradle plugin writes during a build.
 *
 * @property entries dependency classes and the module's own compiled classes, in classpath order
 * @property friends the module's own compiled classes, whose internal declarations its sources may use
 * @property stamp changes whenever the model this was read from changes or a module of the repository on the classpath is rebuilt
 */
internal class ModuleClasspath(
    val module: String,
    val test: Boolean,
    val android: Boolean,
    val boot: List<Path>,
    val entries: List<Path>,
    val friends: List<Path>,
    val compileTarget: String,
    val manifest: ManifestFacts?,
    val lint: LintOptions,
    val origin: Path,
    val stamp: String,
) {
    /** Names everything a compiler session for this classpath is built from. Equal for worktrees that share build outputs. */
    val identity: String = sha256(listOf(stamp, module, test, android, compileTarget, boot, entries, friends).joinToString("|"))
}

/**
 * Finds a module's lint model in the session worktree or a donor and turns it into a classpath.
 *
 * [find] answers from what it last saw. When that is older than [freshMillis] it then looks on [refresher] for modules rebuilt
 * since, so the first request after a build may still get the classpath from before it.
 */
internal class ModuleModels(private val freshMillis: Long, private val refresher: Executor) {
    private sealed interface Library

    private class Jars(val paths: List<Path>) : Library

    private class Dependency(val module: String) : Library

    private class Model(
        val stamp: String,
        val root: Path,
        val directory: Path,
        val android: Boolean,
        val boot: List<Path>,
        val libraries: List<Library>,
        val compileTarget: String,
        val manifest: ManifestFacts?,
        val lint: LintOptions,
    )

    /** What a module gives the modules that compile against it. [written] changes when that is rebuilt. */
    private class Offered(val entries: List<Path>, val written: Long)

    private class Resolved(val model: Model, @Volatile var classpath: ModuleClasspath) {
        @Volatile
        var checked = System.nanoTime()
        val checking = AtomicBoolean()
    }

    private class Located(val root: Path, val directory: Path, val stamp: String)

    private val resolved = ConcurrentHashMap<String, Resolved>()
    private val located = Fresh<String, Located?>(freshMillis)
    private val offers = Fresh<String, Offered>(freshMillis)
    private val declared = ConcurrentHashMap<String, List<Path>>()
    private val markers = ConcurrentHashMap<String, List<Path>>()

    fun find(worktree: Worktree, module: String, test: Boolean): ModuleClasspath? {
        val key = "${worktree.root}|$module|$test"
        val place = located.get(key) { locate(worktree, module, test) } ?: return null
        val known = resolved[key]?.takeIf { it.model.stamp == place.stamp }
        if (known == null) {
            val model = parse(place, module) ?: return null
            return assemble(worktree, module, test, model, null).also { resolved[key] = Resolved(model, it) }
        }
        if (System.nanoTime() - known.checked >= freshMillis * 1_000_000 && known.checking.compareAndSet(false, true)) {
            refresher.execute { refresh(worktree, module, test, known) }
        }
        return known.classpath
    }

    private fun refresh(worktree: Worktree, module: String, test: Boolean, known: Resolved) {
        try {
            known.classpath = assemble(worktree, module, test, known.model, known.classpath)
            known.checked = System.nanoTime()
        } finally {
            known.checking.set(false)
        }
    }

    private fun locate(worktree: Worktree, module: String, test: Boolean): Located? {
        val models = worktree.profile.models
        val candidates = if (test) models.test else models.main
        val (root, directory) =
            worktree.buildRoots()
                .flatMap { root -> candidates.map { root to root.resolve("$module/$it") } }
                .filter { it.second.resolve("module.xml").isRegularFile() }
                .maxByOrNull { (root, directory) -> (if (root == worktree.root) Long.MAX_VALUE else Files.getLastModifiedTime(directory.resolve("module.xml")).toMillis()) }
                ?: return null
        return Located(root, directory, "${directory}:${Files.getLastModifiedTime(directory.resolve("module.xml")).toMillis()}")
    }

    private fun parse(place: Located, module: String): Model? {
        val directory = place.directory
        val libraries = directory.listDirectoryEntries("*-artifact-libraries.xml").firstOrNull() ?: return null
        val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
        val moduleElement = document(directory.resolve("module.xml"))
        val compileNames = mutableSetOf<String>()
        document(directory.resolve("$variant-artifact-dependencies.xml")).children("compile").forEach { compile ->
            compileNames += compile.getAttribute("roots").split(',').filter { it.isNotEmpty() }
            compile.descendants("dependency").forEach { compileNames += it.getAttribute("name") }
        }
        val options = moduleElement.children("lintOptions").firstOrNull()
        val variantElement = document(directory.resolve("$variant.xml"))
        val android = moduleElement.getAttribute("type") != "JAVA_LIBRARY"
        return Model(
            stamp = place.stamp,
            root = place.root,
            directory = directory,
            android = android,
            boot = moduleElement.getAttribute("bootClassPath").split(':').filter { it.isNotEmpty() }.map(Path::of),
            libraries =
                document(libraries).children("library").filter { it.getAttribute("name") in compileNames }.mapNotNull { library ->
                    val jars = library.getAttribute("jars")
                    val project = library.getAttribute("project")
                    when {
                        jars.isNotEmpty() -> Jars(jars.split(':').filter { it.isNotEmpty() }.map(Path::of).filter { it.exists() })
                        project.isNotEmpty() -> Dependency(project.trim(':').replace(':', '/'))
                        else -> null
                    }
                },
            compileTarget = moduleElement.getAttribute("compileTarget"),
            manifest =
                if (android) {
                    ManifestFacts(
                        packageName = variantElement.getAttribute("package"),
                        minSdk = variantElement.getAttribute("minSdkVersion").substringBefore('.'),
                        targetSdk = variantElement.getAttribute("targetSdkVersion").substringBefore('.'),
                        merged =
                            variantElement.getAttribute("mergedManifest").takeIf { it.isNotEmpty() }?.let { place.root.resolve("$module/$it") }?.takeIf { it.isRegularFile() },
                    )
                } else {
                    null
                },
            lint =
                LintOptions(
                    disabled = options?.getAttribute("disable").orEmpty().split(',').filter { it.isNotEmpty() },
                    warningsAsErrors = options?.getAttribute("warningsAsErrors") == "true",
                    severities = options?.descendants("severity").orEmpty().associate { it.getAttribute("id") to it.getAttribute("severity") },
                ),
        )
    }

    /** The classpath of [model] as the build outputs are now, or [last] when nothing on it was rebuilt. */
    private fun assemble(worktree: Worktree, module: String, test: Boolean, model: Model, last: ModuleClasspath?): ModuleClasspath {
        val offered = model.libraries.map { library -> (library as? Dependency)?.let { offer(worktree, model.root, it.module) } }
        val ownRoot = if (classOutputs(worktree, worktree.root, module).isNotEmpty()) worktree.root else model.root
        val own = classOutputs(worktree, ownRoot, module)
        val written = offered.fold(compiled(worktree, ownRoot, module)) { sum, offer -> 31 * sum + (offer?.written ?: 0) }
        val stamp = "${model.stamp}|$written"
        if (last?.stamp == stamp) {
            return last
        }
        val entries = mutableSetOf<Path>()
        model.libraries.zip(offered).forEach { (library, offer) ->
            entries += (library as? Jars)?.paths ?: offer!!.entries
        }
        entries += own
        return ModuleClasspath(module, test, model.android, model.boot, entries.toList(), own, model.compileTarget, model.manifest, model.lint, model.directory, stamp)
    }

    private fun offer(worktree: Worktree, root: Path, module: String): Offered =
        offers.get("$root|$module") { offered(worktree, root, module) }

    /**
     * The jars the build of [module] under [root] made for the modules that depend on it, unless the module has compiled since,
     * else its class directories. An analyzer opens a jar once and lists a class directory on every lookup into it.
     */
    private fun offered(worktree: Worktree, root: Path, module: String): Offered {
        val base = root.resolve(module)
        val compiled = compiled(worktree, root, module)
        for (names in worktree.profile.models.dependencyJars) {
            val jars = names.map { base.resolve(it.replace("{name}", base.fileName.toString())) }
            val written = jars.map { it.toFile().lastModified() }
            if (written.first() == 0L) {
                continue
            }
            if (written.first() < compiled) {
                break
            }
            return Offered(jars.filterIndexed { index, _ -> written[index] != 0L }, written.fold(0L) { sum, at -> 31 * sum + at })
        }
        return Offered(classOutputs(worktree, root, module), compiled)
    }

    /** When Kotlin last compiled [module] under [root]: the newest module marker, which the compiler rewrites on every run, or 0 without one. */
    private fun compiled(worktree: Worktree, root: Path, module: String): Long {
        val key = "$root|$module"
        val known =
            markers[key] ?: declaredOutputs(worktree, root, module)
                .map { it.resolve("META-INF") }
                .filter { it.isDirectory() }
                .flatMap { directory -> runCatching { directory.listDirectoryEntries("*.kotlin_module") }.getOrDefault(emptyList()) }
                .also {
                    if (it.isNotEmpty()) {
                        markers[key] = it
                    }
                }
        return known.maxOfOrNull { it.toFile().lastModified() } ?: 0
    }

    /** The compiled main classes of [module] under [root] that exist now. */
    private fun classOutputs(worktree: Worktree, root: Path, module: String): List<Path> =
        declaredOutputs(worktree, root, module).filter { it.exists() }

    /** Where the main classes of [module] under [root] are compiled to, from its own lint model when it has one. */
    private fun declaredOutputs(worktree: Worktree, root: Path, module: String): List<Path> {
        val key = "$root|$module"
        declared[key]?.let { return it }
        val base = root.resolve(module)
        val model = worktree.profile.models.main.map { base.resolve(it) }.firstOrNull { it.resolve("module.xml").isRegularFile() }
        val libraries = model?.listDirectoryEntries("*-artifact-libraries.xml")?.firstOrNull() ?: return worktree.profile.models.fallbackClasses.map { base.resolve(it) }
        val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
        return document(model.resolve("$variant.xml")).children("artifact")
            .flatMap { artifact -> artifact.getAttribute("classOutputs").split(':').filter { it.isNotEmpty() }.map { base.resolve(it) } }
            .also { declared[key] = it }
    }

    private fun document(file: Path): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile()).documentElement

    private fun Element.children(name: String): List<Element> =
        generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().filter { it.tagName == name }.toList()

    private fun Element.descendants(name: String): List<Element> {
        val nodes = getElementsByTagName(name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
