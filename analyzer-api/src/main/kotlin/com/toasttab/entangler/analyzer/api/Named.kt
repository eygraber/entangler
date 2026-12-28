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
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * The Kotlin files among [sources], other than [own], that declare at the top level a name [content] uses. First, in import
 * order, the files in the directory of an import's package that declare the imported name. Then the files in the directories
 * of the content's own package and of its wildcard-imported packages that declare a word of the content.
 *
 * A class file leaves out what an analyzer reads of such a declaration in source: a function's body, the initializer of a
 * property that is no constant and the annotations the compiler does not keep. A declaration in a directory that is not named
 * after its package is not found, nor a member reached without naming anything its file declares at the top level.
 *
 * @param own the file that holds [content]
 * @param sources the source directories of the module that [own] may use
 * @param declared the names a file declares at the top level, as [topLevelNames] tells them from its text
 */
fun named(own: Path, content: String, sources: List<Path>, declared: (Path) -> Set<String>): List<Path> {
    val listed = mutableMapOf<Path, List<Path>>()

    fun within(directory: Path, names: Set<String>): List<Path> =
        listed
            .getOrPut(directory) {
                if (directory.isDirectory()) {
                    runCatching { directory.listDirectoryEntries("*$KOTLIN") }.getOrDefault(emptyList()).sorted()
                } else {
                    emptyList()
                }
            }
            .filter { file -> file != own && declared(file).any(names::contains) }

    val words = WORD.findAll(content).mapTo(mutableSetOf()) { it.value }
    val imports = IMPORT.findAll(content).map { it.groupValues[1].split('.') to it.groupValues[2].isNotEmpty() }.toList()
    val imported =
        imports.filter { (_, whole) -> !whole }.flatMap { (names, _) ->
            sources.flatMap { directory ->
                (names.size - 1 downTo 1).flatMap { within(directory.resolve(names.take(it).joinToString("/")), setOf(names[it])) }
            }
        }
    val whole = imports.filter { (_, whole) -> whole }.map { it.first }
    val packages = listOfNotNull(PACKAGE.find(content)?.groupValues?.get(1)?.split('.')) + whole
    val shared = listOfNotNull(own.parent) + sources.flatMap { directory -> packages.map { directory.resolve(it.joinToString("/")) } }
    return (imported + shared.distinct().flatMap { within(it, words) }).distinct()
}

/**
 * The names [text], a Kotlin file, declares at the top level: its classes, objects, type aliases, functions and properties
 * whose declaration starts a line, by the name a use of them has, which for an extension is the one after its receiver.
 */
fun topLevelNames(text: String): Set<String> =
    DECLARATION.findAll(text).mapNotNullTo(mutableSetOf()) { match ->
        val rest = match.groupValues[2]
        if (match.groupValues[1] in TYPES) {
            WORD.matchAt(rest, 0)?.value
        } else {
            val declarator = withoutTypeParameters(rest).substringBefore('(').substringBefore(':').substringBefore('=').trim()
            declarator.substringAfterLast('.').trim('`', ' ').takeIf(WORD::matches)
        }
    }

/** [declaration] from after a leading list of type parameters, when it starts with one. */
private fun withoutTypeParameters(declaration: String): String {
    if (!declaration.startsWith('<')) {
        return declaration
    }
    var depth = 0
    declaration.forEachIndexed { index, character ->
        when (character) {
            '<' -> depth++
            '>' -> depth--
        }
        if (depth == 0) {
            return declaration.substring(index + 1).trimStart()
        }
    }
    return ""
}

/** How many of the files a Kotlin file names an analyzer reads as source with it. */
const val MAX_NAMED_SOURCES = 24

private val WORD = Regex("""[A-Za-z_]\w*""")
private val IMPORT = Regex("""(?m)^import\s+([\w.]+?)(\.\*)?(?:\s+as\s+\w+)?\s*$""")
private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
private val TYPES = setOf("class", "interface", "object", "typealias")
private val DECLARATION =
    Regex("""(?m)^(?:@[\w.]+(?:\([^)\n]*\))?\s+|[a-z]+[ \t]+)*?(class|interface|object|typealias|fun|val|var)\s+(?!interface\b)(.*)$""")
