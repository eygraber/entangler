/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.analyzer.api

/** The classpath that the source set of the target's module compiles against. Calls [otherwise] with the reason when there is none. */
inline fun Host.classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
    val checkout = target.checkout
    val owner = build.wiring(checkout).owner(target.relPath)
    val module = owner?.dir?.takeIf { it.isNotEmpty() } ?: otherwise(Plan.Skip("module", "not inside a synced Gradle module"))
    val sources = sourcesOf(target.relPath, module)
    return build.classpath(checkout, module, sources) ?: run {
        val missing =
            when {
                owner.compile == null -> "$module does not run Android lint, whose model is where a classpath comes from"

                build.outdated(
                    checkout,
                    target.relPath
                ) -> "a build script changed since the build was synced: what $module/$sources compiles against is known once it is synced again"

                else -> null
            }
        val writer = owner.compile?.writer(sources)?.let(owner::named)
        val next = writer?.let { "$it writes it" } ?: "the sync named no task that writes one"
        otherwise(
            Plan.Skip(
                "classpath",
                missing ?: "no worktree has built a lint model that covers $module/$sources ($next)",
                listOfNotNull(writer.takeIf { missing == null }),
                sync = missing != null && owner.compile != null,
            )
        )
    }
}

/**
 * Whether [classpath] is still what the target compiles against and all its entries exist. It is false while a build is
 * rewriting a module's models and classes, and results compiled against the classpath in the meantime are unreliable.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath): Boolean {
    if (!classpath.entries.all(files::exists)) {
        return false
    }
    reread(target, classpath)
    return classpath(target) { return false }.stamp == classpath.stamp
}

/** Reads again what the target compiles against, the sources [classpath] was found for. */
fun Host.reread(target: Target, classpath: ModuleClasspath) =
    build.reread(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module))

/**
 * Whether [classpath] is still what the target compiles against for [variant], a variant other than the usual one, and all its
 * entries exist.
 */
fun Host.steady(target: Target, classpath: ModuleClasspath, variant: String): Boolean {
    if (!classpath.entries.all(files::exists)) {
        return false
    }
    reread(target, classpath)
    return build.classpath(target.checkout, classpath.module, sourcesOf(target.relPath, classpath.module), variant)?.stamp == classpath.stamp
}

/**
 * The classpaths to lint the target against: one for each variant the checkout's commands have asked lint for, and the one
 * [classpath] gives while none has.
 */
inline fun Host.classpaths(target: Target, otherwise: (Plan.Skip) -> Nothing): List<ModuleClasspath> {
    val usual = classpath(target, otherwise)
    return build.asked(target.checkout, usual.module, sourcesOf(target.relPath, usual.module)).ifEmpty { listOf(usual) }
}

/** What a run says whose classpath a build was rewriting under it: nothing of the file, which is to be asked about again. */
val REBUILDING =
    Verdict(
        Outcome.FAILED,
        emptyList(),
        "a build was rewriting the classes this file compiles against: check again once the build has ended",
        unsettled = true
    )
