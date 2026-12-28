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

import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.tool.CompileError
import java.nio.file.Path

/**
 * Whether [content] names something of a package that one of [entries] has a class of, where [packages] says which packages a
 * jar or a class directory has: the package followed by a dot, as an import and a qualified name have it, or the package the
 * file itself is in. Content that names none of them compiles the same with and without those entries.
 */
internal fun names(content: String, entries: List<Path>, packages: (Path) -> Set<String>): Boolean {
    val own = PACKAGE.find(content)?.groupValues?.get(1)
    return entries.any { entry -> packages(entry).any { it == own || "$it." in content } }
}

/**
 * The compiler errors a file has for the variant [variant] and not for the usual one, as findings that say so. None is left
 * out as code a build has yet to generate: the file compiled for the usual variant against the same generated code.
 */
internal fun elsewhere(errors: List<CompileError>, variant: String): List<Finding> =
    compilerFindings(errors, false).map { it.copy(message = "does not compile for ${variant.replaceFirstChar(Char::lowercase)}: ${it.message}") }

private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
