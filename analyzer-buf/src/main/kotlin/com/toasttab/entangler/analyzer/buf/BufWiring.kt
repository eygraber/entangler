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

package com.toasttab.entangler.analyzer.buf

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * One directory of the workspace the buf plugin makes of a project: [dir] relative to the checkout, under the [name] it gets there.
 *
 * @property linted whether the project's lint task reads the directory, and not only what it imports
 */
class BufModule(
    val dir: String,
    val name: String,
    val linted: Boolean
)

/**
 * buf as a project's build runs it through the buf plugin.
 *
 * @property dir the project's directory, relative to the checkout
 * @property exe the buf executable, as Gradle fetched it
 * @property config the file that holds buf's configuration, relative to the checkout, or absolute when Gradle fetched it, or null
 * when the build leaves buf to its defaults
 * @property configHash names the content [config] had at the sync
 * @property formats whether the build has buf check how the files are formatted as well
 * @property workspaceFile whether the project's directory has a workspace file, which the plugin leaves buf to find
 * @property modules the directories of the workspace that the plugin makes when the project has the protobuf plugin. Empty without it.
 * @property workspace the `buf.yaml` the plugin writes for that workspace, or null without the protobuf plugin
 * @property unable why the sync could not read how the build runs buf, or null when it read it
 */
class BufWiring(
    val dir: String,
    val exe: String?,
    val config: String?,
    val configHash: String?,
    val formats: Boolean,
    val workspaceFile: Boolean,
    val modules: List<BufModule>,
    val workspace: String?,
    val unable: String?,
) {
    /** The directory the build lints that holds [relPath], when it is protobuf: a module with the protobuf plugin, else the project's. */
    fun holder(relPath: String): String? {
        if (!relPath.endsWith(PROTO)) {
            return null
        }
        val directories = if (workspace == null) listOf(dir) else modules.filter { it.linted }.map { it.dir }
        return directories.firstOrNull { it.isEmpty() || relPath.startsWith("$it/") }
    }
}

private const val PROTO = ".proto"

/** The project's buf plugin as it reported it, or null for a project without the plugin. */
internal val ProjectWiring.buf: BufWiring?
    get() = section(BufSections.id) as BufWiring?

/** Reads the buf plugin a project reported. */
internal object BufSections : SectionParser {
    override val id: String = "buf"

    override fun project(section: JsonObject, sharing: Sharing): BufWiring {
        val report = section.reported<BufReport>()
        return BufWiring(
            dir = sharing.text(report.dir),
            exe = report.exe,
            config = report.config,
            configHash = report.configHash,
            formats = report.format,
            workspaceFile = report.workspaceFile,
            modules = report.modules.map { BufModule(sharing.text(it.dir), sharing.text(it.name), it.linted) },
            workspace = report.workspace,
            unable = report.unable,
        )
    }
}

@Serializable
private class BufReport @SkippedByGeneratedSerializer constructor() {
    val dir: String = ""
    val exe: String? = null
    val config: String? = null
    val configHash: String? = null
    val format: Boolean = false
    val workspaceFile: Boolean = false
    val modules: List<BufModuleReport> = emptyList()
    val workspace: String? = null
    val unable: String? = null
}

@Serializable
private class BufModuleReport @SkippedByGeneratedSerializer constructor() {
    val dir: String = ""
    val name: String = ""
    val linted: Boolean = false
}
