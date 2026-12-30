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

import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

/** The file extension of a Kotlin source file. */
const val KOTLIN = ".kt"

/** A project's main source set, relative to the project. */
const val MAIN_SOURCES = "src/main"

/** A module's main manifest where a lint model names none, relative to the module. */
const val MAIN_MANIFEST = "$MAIN_SOURCES/AndroidManifest.xml"

/** Whether the file at [relPath] is an XML resource file of a source set: values, a layout, a drawable and the like, in any configuration. */
fun isResource(relPath: String): Boolean =
    RESOURCE_FILE.containsMatchIn(relPath)

/**
 * The files that hold the same resources as the resource file at [relPath] under [root] for other configurations, such as the
 * translations of a values file or a layout's landscape form: those of its name in the other directories of its resource type
 * beside its own, of which [exists] says whether a file is there. Lint compares them with it.
 */
fun configurations(root: Path, relPath: String, exists: (Path) -> Boolean): List<String> {
    val directory = relPath.substringBeforeLast('/')
    val resources = directory.substringBeforeLast('/')
    val type = directory.substringAfterLast('/').substringBefore('-')
    val name = relPath.substringAfterLast('/')
    return runCatching { root.resolve(resources).listDirectoryEntries("{$type,$type-*}") }
        .getOrDefault(emptyList())
        .map { "$resources/${it.fileName}/$name" }
        .filter { it != relPath && exists(root.resolve(it)) }
        .sorted()
}

/** The directory, relative to the module at [module], of the source set that holds the file at [relPath]: `src/main` and the like. */
fun sourcesOf(relPath: String, module: String): String {
    val inside = relPath.removePrefix("$module/")
    return if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
}

private val RESOURCE_FILE = Regex("""(^|/)src/[^/]+/res/[^/]+/[^/]+\.xml$""")
