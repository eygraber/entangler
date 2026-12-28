package com.toasttab.entangler.analyzer.api

/** The classpath that the source set of the target's module compiles against. Calls [otherwise] with the reason when there is none. */
inline fun Host.classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
    val checkout = target.checkout
    val owner = build.wiring(checkout).owner(target.relPath)
    val module = owner?.dir?.takeIf { it.isNotEmpty() } ?: otherwise(Plan.Skip("module", "not inside a synced Gradle module"))
    val sources = sourcesOf(target.relPath, module)
    val missing =
        if (owner.lint == null) {
            "$module does not run Android lint, whose model is where a classpath comes from"
        } else {
            "no worktree has built a lint model that covers $module/$sources"
        }
    return build.classpath(checkout, module, sources) ?: otherwise(Plan.Skip("classpath", missing))
}

/**
 * Whether [classpath] is still what the target compiles against and all its entries exist. It is false while a build is
 * rewriting a module's models and classes, and results compiled against the classpath in the meantime are unreliable.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath): Boolean =
    classpath.entries.all(files::exists) && classpath(target) { return false }.stamp == classpath.stamp

/**
 * Whether [classpath] is still what the target compiles against for [variant], a variant other than the usual one, and all its
 * entries exist.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath, variant: String): Boolean =
    classpath.entries.all(files::exists) &&
        build.classpath(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module), variant)?.stamp == classpath.stamp

/**
 * The classpaths to lint the target against: one for each variant the checkout's commands have asked lint for, and the one
 * [classpath] gives while none has.
 */
inline fun Host.classpaths(target: Target, otherwise: (Plan.Skip) -> Nothing): List<ModuleClasspath> {
    val usual = classpath(target, otherwise)
    return build.asked(target.checkout, usual.module, sourcesOf(target.relPath, usual.module)).ifEmpty { listOf(usual) }
}
