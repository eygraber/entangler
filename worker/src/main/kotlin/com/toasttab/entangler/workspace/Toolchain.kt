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

package com.toasttab.entangler.workspace

import com.toasttab.entangler.Fresh
import org.tomlj.Toml
import org.tomlj.TomlTable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists

/**
 * Reads what a version catalog pins, and locates the rule artifacts a worktree or a donor has built.
 *
 * @param fresh how long it is believed that a file or directory is there or not before that is looked up again
 */
internal class Toolchain(
    fresh: Duration
) {
    private class Versions(
        val stamp: FileTime,
        val values: Map<String, String>
    )

    private val versions = ConcurrentHashMap<Path, Versions>()
    private val catalogs = Fresh<Path, Versions?>(fresh)
    private val artifacts = Fresh<Pair<Path, String>, Path?>(fresh)

    /** What the catalog at [catalog] pins now, by key. Empty without the catalog. */
    fun versions(catalog: Path): Map<String, String> =
        catalogs.get(catalog, ::read)?.values.orEmpty()

    /** Has the next request about the catalog at [catalog] read it again, for a reader that was told it changed. */
    fun changed(catalog: Path) {
        catalogs.forget(catalog)
    }

    /** Has the next request about every catalog read it again. */
    fun changed() {
        catalogs.clear()
    }

    private fun read(catalog: Path): Versions? {
        if (!catalog.exists()) {
            return null
        }
        val stamp = Files.getLastModifiedTime(catalog)
        return versions[catalog]?.takeIf { it.stamp == stamp } ?: Versions(stamp, catalogVersions(catalog)).also { versions[catalog] = it }
    }

    /** The artifact at [relPath] as built in this worktree, else the most recently built copy among the donors. */
    fun built(worktree: Worktree, relPath: String): Path? =
        artifacts.get(worktree.root to relPath) { _ ->
            val roots = worktree.buildRoots()
            roots.first().resolve(relPath).takeIf { it.exists() }
                ?: roots.map { it.resolve(relPath) }.filter { it.exists() }.maxByOrNull { Files.getLastModifiedTime(it) }
        }
}

/** What the catalog at [catalog] pins. See the other [catalogVersions]. */
internal fun catalogVersions(catalog: Path): Map<String, String> =
    catalogVersions(Toml.parse(catalog))

/** The `[versions]` table of the catalog [toml]: each plain version, and for a rich version the one it requires, pins or prefers. */
internal fun catalogVersions(toml: TomlTable): Map<String, String> {
    val versions = toml.getTable("versions") ?: return emptyMap()
    return versions
        .keySet()
        .mapNotNull { name ->
            when (val value = versions.get(listOf(name))) {
                is String -> name to value
                is TomlTable -> RICH_VERSION_KEYS.firstNotNullOfOrNull(value::getString)?.let { name to it }
                else -> null
            }
        }
        .toMap()
}

/** The version keys the libraries and plugins of the catalog [toml] refer to, by the Maven group of each library and the id of each plugin. */
internal fun catalogReferences(toml: TomlTable): Map<String, Set<String>> {
    val references = mutableMapOf<String, MutableSet<String>>()
    for ((section, owner) in listOf(
        "libraries" to { entry: TomlTable -> entry.getString("module")?.substringBefore(':') ?: entry.getString("group") },
        "plugins" to { entry: TomlTable -> entry.getString("id") }
    )) {
        val table = toml.getTable(section) ?: continue
        for (name in table.keySet()) {
            val entry = table.get(listOf(name)) as? TomlTable ?: continue
            val key = (entry.get(listOf("version")) as? TomlTable)?.getString("ref") ?: continue
            references.getOrPut(owner(entry) ?: continue) { sortedSetOf() } += key
        }
    }
    return references
}

private val RICH_VERSION_KEYS = listOf("require", "strictly", "prefer")
