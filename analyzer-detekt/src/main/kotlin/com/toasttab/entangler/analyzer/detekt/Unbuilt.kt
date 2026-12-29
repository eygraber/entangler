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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Unbuilt
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

/**
 * The Kotlin files among [sources] that [content] depends on by name and that the build has no class for among [outputs]: those
 * named as an import names a class, and those in the directory of [own], which share its package. A build that has not compiled
 * a source set, or whose last compilation of it failed, leaves none.
 *
 * @param own the file that holds [content]
 * @param sources the source directories of the module that [own] may use
 * @param outputs the directories the build compiles the module's classes to
 */
internal fun unbuilt(own: Path, content: String, sources: List<Path>, outputs: List<Path>): List<Path> {
    val imported = IMPORT.findAll(content).map { it.groupValues[1].split('.') }.toList()
    val named =
        sources.flatMap { directory ->
            imported.flatMap { names -> (names.size downTo 2).map { directory.resolve(names.take(it).joinToString("/") + KOTLIN) } }
        }
    val beside = own.parent?.let { runCatching { it.listDirectoryEntries("*$KOTLIN") }.getOrNull() }.orEmpty().sorted()
    return (named + beside).distinct().filter { file ->
        val directory = sources.firstOrNull { file.startsWith(it) }
        file != own && directory != null && file.isRegularFile() && !built(directory.relativize(file).toString().removeSuffix(KOTLIN), outputs)
    }
}

/**
 * Whether a Kotlin or Java file under [sources] is where the compiler would look for one of [names] that [content] uses: a file
 * named for it in the content's own package, or a file along the path of an import whose package or own name it is. A name
 * that follows the file's in an import, a member of what the file declares, does not count.
 */
internal fun filed(content: String, sources: List<Path>, names: Set<String>): Boolean {
    val own = PACKAGE.find(content)?.groupValues?.get(1)?.split('.').orEmpty()
    val beside = names.map { own + it }
    val imported =
        IMPORT.findAll(content).map { it.groupValues[1].split('.') }.flatMap { segments ->
            (segments.size downTo 1).map { segments.take(it) }.filter { path -> path.any(names::contains) }
        }
    return (beside + imported).any { path ->
        sources.any { directory -> COMPILED.any { directory.resolve(path.joinToString("/") + it).isRegularFile() } }
    }
}

/**
 * Whether [set], whose classes the classpath lacks, accounts for one of the unresolved [names] that [content] uses: the build
 * generates sources for the set, [own] is a file of it, and no file under [visible] is where the compiler would look for the
 * name. Such a name is one the build generates or a typo, so a typo in a file of the set is told as not built too. The output
 * of the task that builds the set tells the two apart.
 *
 * @param own the file that holds [content]
 * @param visible the source directories whose declarations [own] may use
 */
internal fun generated(set: Unbuilt, own: Path, content: String, visible: List<Path>, names: Set<String>): Boolean =
    set.generated && set.sources.any(own::startsWith) && names.any { !filed(content, visible, setOf(it)) }

/**
 * Whether the unresolved [name] at [line] and [column] of [content], both counted from 1, is one a build would generate into the
 * module that has the source directories [visible]: a name used bare that the content's own package would hold, or one imported
 * from a package that a source directory has. A member of something else, and a name imported from a package of another module,
 * is not.
 */
internal fun ownName(content: String, visible: List<Path>, name: String, line: Int, column: Int): Boolean {
    val text = content.lineSequence().elementAtOrNull(line - 1).orEmpty()
    val imports = IMPORT.findAll(content).map { it.groupValues[1].split('.') }.filter { it.last() == name }.toList()
    val importing = text.trimStart().startsWith("import ")
    if (!importing && text.getOrNull(column - 2) == '.') {
        return false
    }
    val named = if (importing) imports.filter { text.contains(it.joinToString(".")) } else imports
    return (named.isEmpty() && !importing) ||
        named.any { path -> visible.any { it.resolve(path.dropLast(1).joinToString("/")).isDirectory() } }
}

/**
 * What is said of the unresolved [name] in a file of [set], whose classes are built and which the build generates sources for,
 * when no source file is where the compiler would look for the name.
 */
internal fun ungenerated(name: String, set: Unbuilt): String =
    "No source file here declares $name. The build generates sources for ${set.named}: if $name is one it generates, " +
        (set.builder?.let { "$it makes it" } ?: "compiling them with Gradle makes it") +
        ", and the file is checked again here once that has run."

private fun built(name: String, outputs: List<Path>): Boolean =
    outputs.any { it.resolve("$name.class").exists() || it.resolve("${name}Kt.class").exists() }

private const val JAVA = ".java"
private val COMPILED = listOf(KOTLIN, JAVA)
private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
private val IMPORT = Regex("""(?m)^import\s+([\w.]+)""")
