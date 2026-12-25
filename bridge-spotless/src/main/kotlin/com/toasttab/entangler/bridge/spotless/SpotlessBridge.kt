package com.toasttab.entangler.bridge.spotless

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.Lint
import com.diffplug.spotless.SpotlessCache
import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Runs the steps of one Spotless format as the build configured them, on the build's own Spotless: each step is the object the
 * build made, written out by the sync and read back here. Calls may overlap.
 *
 * Request keys: `content`, `path` (the file's real path), `root` (the checkout the file is in), `ending` (the line ending the
 * format leaves) and `steps`, in the format's order, each with `name`, `id`, `bytes` (the step as the sync wrote it), `local`
 * (for each file of the checkout that the step names, relative to the checkout, the file to read in its place) and, for a step
 * that reads the file it is handed and not the content, `file` (a file that holds the content, to hand it in place of `path`).
 *
 * Reply keys: `content` (the file as the format leaves it), `changed` (the names of the steps that rewrote it), `lints` (step,
 * line, code and detail of what a step reports and cannot correct, placed in `content`) and `failed` (step and reason, for a step
 * that could not work on the content at all). A reply with `unable` alone says why a step could not be read.
 */
class SpotlessBridge :
    Bridge,
    AutoCloseable {
    private class Asked(
        val name: String,
        val key: String,
        val step: FormatterStep,
        val file: File?
    )

    private val idle = ConcurrentHashMap<String, ConcurrentLinkedQueue<FormatterStep>>()

    override fun apply(request: Request): Reply {
        val root = request["root"] as String
        val asked = mutableListOf<Asked>()
        try {
            for (described in request["steps"] as List<*>) {
                val step = described as Map<*, *>
                val local = (step["local"] as Map<*, *>).entries.associate { (inside, place) -> inside as String to place as String }
                val key = "${step["id"]}|$root|$local"
                val thawed =
                    try {
                        idle[key]?.poll() ?: thaw(step["bytes"] as ByteArray, root, local)
                    } catch (failure: Exception) {
                        return mapOf("unable" to "${step["name"]}: $failure")
                    } catch (failure: LinkageError) {
                        return mapOf("unable" to "${step["name"]}: $failure")
                    }
                asked += Asked(step["name"] as String, key, thawed, (step["file"] as String?)?.let(::File))
            }
            return run(asked, request["content"] as String, File(request["path"] as String), request["ending"] as String)
        } finally {
            asked.forEach(::keep)
        }
    }

    /** What Spotless's own check of a file does: every step in turn, a step that throws leaving the content as it found it. */
    private fun run(asked: List<Asked>, original: String, file: File, ending: String): Reply {
        var content = LineEnding.toUnix(original)
        val saw = mutableListOf<String>()
        val thrown = mutableListOf<Throwable?>()
        val changed = mutableListOf<String>()
        for (one in asked) {
            saw += content
            thrown +=
                try {
                    val next = one.step.format(content, one.file ?: file)?.let(LineEnding::toUnix)
                    if (next != null && next != content) {
                        changed += one.name
                        content = next
                    }
                    null
                } catch (failure: Throwable) {
                    unlessFatal(failure)
                }
        }
        val lints = mutableListOf<List<String>>()
        val failed = mutableListOf<List<String>>()
        asked.forEachIndexed { index, one ->
            val first = thrown[index]
            val handed = one.file ?: file
            val failure = if (first == null || saw[index] == content) first else again(one.step, content, handed)
            val told = if (first == null) reported(one.step, content, handed) else failure?.let(::lintsOf)
            when {
                told != null -> told.forEach { lints += listOf(one.name, it.lineStart.toString(), it.shortCode, it.detail.replace('\n', ' ')) }
                failure != null -> failed += listOf(one.name, failure.toString().lineSequence().first())
            }
        }
        return mapOf(
            "content" to if (ending == UNIX) content else content.replace(UNIX, ending),
            "changed" to changed,
            "lints" to lints,
            "failed" to failed,
        )
    }

    /** What [step] throws for [content], which is where the steps after it left what it first saw. */
    private fun again(step: FormatterStep, content: String, file: File): Throwable? =
        try {
            step.format(content, file)
            null
        } catch (failure: Throwable) {
            unlessFatal(failure)
        }

    /** What a step that formatted without throwing still reports. Empty for a Spotless too old to have steps that report. */
    private fun reported(step: FormatterStep, content: String, file: File): List<Lint> =
        try {
            step.lint(content, file).orEmpty()
        } catch (_: LinkageError) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }

    /** The lints [failure] carries, or null when it is not how a step reports them. */
    private fun lintsOf(failure: Throwable): List<Lint>? =
        try {
            (failure as? Lint.Has)?.lints
        } catch (_: LinkageError) {
            null
        }

    private fun unlessFatal(failure: Throwable): Throwable =
        if (failure is VirtualMachineError) throw failure else failure

    private fun thaw(bytes: ByteArray, root: String, local: Map<String, String>): FormatterStep =
        Thawing(ByteArrayInputStream(bytes), javaClass.classLoader, root, local).use { it.readObject() as FormatterStep }

    /** Keeps a step for the next request with the same key. When the kept steps reach the limit, all of them are let go. */
    private fun keep(asked: Asked) {
        if (idle.size >= KEY_LIMIT && !idle.containsKey(asked.key)) {
            release()
        }
        idle.computeIfAbsent(asked.key) { ConcurrentLinkedQueue() }.offer(asked.step)
    }

    private fun release() {
        for (key in idle.keys.toList()) {
            idle.remove(key)?.forEach { step ->
                try {
                    (step as? AutoCloseable)?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun close() {
        release()
        try {
            SpotlessCache.clearOnce(Any())
        } catch (_: LinkageError) {
        }
    }
}

/**
 * Reads a step the sync wrote, with classes from [loader]. A file the sync wrote as a path under [MARK] becomes the file [local]
 * gives for it, or else that path under [root].
 */
private class Thawing(
    input: InputStream,
    private val loader: ClassLoader,
    private val root: String,
    private val local: Map<String, String>
) : ObjectInputStream(input) {
    init {
        enableResolveObject(true)
    }

    override fun resolveClass(desc: ObjectStreamClass): Class<*> =
        try {
            Class.forName(desc.name, false, loader)
        } catch (_: ClassNotFoundException) {
            super.resolveClass(desc)
        }

    override fun resolveObject(held: Any?): Any? =
        when (held) {
            is File -> placed(held.path)?.let(::File) ?: held
            is String -> placed(held) ?: held
            else -> held
        }

    private fun placed(path: String): String? {
        if (path != MARK && !path.startsWith("$MARK/")) {
            return null
        }
        val inside = path.removePrefix(MARK).removePrefix("/")
        return local[inside] ?: if (inside.isEmpty()) root else "$root/$inside"
    }
}

private const val MARK = "/@entangler-checkout@"
private const val UNIX = "\n"
private const val KEY_LIMIT = 64
