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

package com.toasttab.entangler.sync

import org.gradle.api.file.SourceDirectorySet

/** What the Kotlin plugin calls the platforms whose classes an Android or a JVM project compiles against, the Android one first. */
private val JVM_PLATFORMS = listOf("androidJvm", "jvm")

/** What the Kotlin plugin names the compilation of a target's main sources. */
private const val MAIN_COMPILATION = "main"

/**
 * The source directories a multiplatform project compiles its main classes from for Android, else for the JVM, those every
 * target shares among them. Null for a project that is not multiplatform or has neither target.
 */
internal fun ProjectReader.multiplatformMain(): List<String>? {
    val targets = project.extensions.findByName("kotlin")?.readOrNull<Iterable<Any>>("targets") ?: return null
    val target =
        JVM_PLATFORMS.firstNotNullOfOrNull { platform -> targets.firstOrNull { it.read<Any>("platformType").toString() == platform } }
            ?: return null
    return target
        .read<Iterable<Any>>("compilations")
        .filter { it.read<String>("compilationName") == MAIN_COMPILATION }
        .flatMap { it.read<Iterable<Any>>("allKotlinSourceSets") }
        .flatMap { it.read<SourceDirectorySet>("kotlin").srcDirs }
        .map(::rel)
        .distinct()
}
