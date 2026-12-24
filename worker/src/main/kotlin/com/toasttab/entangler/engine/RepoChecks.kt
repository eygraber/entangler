package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path

/**
 * The repository's own whole-repo checks, called in process from the distribution a worktree has built. They look at the whole
 * tree, so they run per worktree, not per file.
 */
internal class RepoChecks(private val host: Host) {
    private val loaders = Loaders(1)

    /**
     * Null when the profile declares no repo checks or no worktree has built them.
     *
     * @param observe called after each check with its name and how many microseconds it took
     */
    @Synchronized
    fun run(worktree: Worktree, observe: (String, Long) -> Unit): Analysis? {
        val profile = worktree.profile.repoChecks ?: return null
        val distribution = host.toolchain.built(worktree, profile.distribution) ?: return null
        val loader = loaders.get(jars(distribution)).loader
        return timed {
            withContextLoader(loader) {
                val holder = loader.loadClass(profile.checksHolder)
                val companion = holder.getField("Companion").get(null)
                val checks = companion.javaClass.methods.first { it.name.startsWith("getCHECKS") }.invoke(companion) as List<*>
                val contextClass = loader.loadClass(profile.contextClass)
                val context = contextClass.getConstructor(Path::class.java).newInstance(worktree.root)
                val findings = ArrayList<Finding>()
                val failures = ArrayList<String>()
                for (check in checks.filterNotNull()) {
                    val name = check.call("getName").toString()
                    val started = System.nanoTime()
                    try {
                        val result = check.javaClass.getMethod("run", contextClass, Path::class.java).invoke(check, context, worktree.root)!!
                        (result.call("getViolations") as List<*>).filterNotNull().mapTo(findings) { violation ->
                            Finding("repo-check", name, "${violation.call("getDetail")} Fix: ${check.call("getFix")}", 0, 0)
                        }
                    } catch (failure: ReflectiveOperationException) {
                        failures += "$name: ${failure.cause ?: failure}"
                    }
                    observe(name, (System.nanoTime() - started) / 1_000)
                }
                Verdict(Outcome.OK, findings, failures.takeIf { it.isNotEmpty() }?.joinToString("; "))
            }
        }
    }
}
