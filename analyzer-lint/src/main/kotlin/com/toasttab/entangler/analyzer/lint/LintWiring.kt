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

package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * @property agp the Android Gradle plugin's version, which decides lint's unless [version] overrides it
 * @property checks the jars of the lint checks the build adds to lint's own
 * @property config the project's lint configuration file, or null when it has none
 * @property baseline the project's lint baseline, or null when it has none
 * @property variants the variants each of the project's tasks that run nothing but lint runs it for, by the task's name
 * @property groovy the jars of the Groovy the build's Gradle runs on, with which lint reads a Groovy build script
 * @property classpath the jars the Android Gradle plugin runs lint from, as the build's Gradle resolved them
 * @property unable why Gradle could not resolve those jars, or null when it did
 * @property dependencies whether the project's lint also judges the projects it depends on, as part of itself
 */
class LintWiring(
    val agp: String?,
    val version: String?,
    val checks: List<String>,
    val config: String?,
    val baseline: String?,
    val variants: Map<String, List<String>>,
    val groovy: List<String>,
    val classpath: List<String>,
    val unable: String?,
    val dependencies: Boolean,
)

/** The project's Android lint as it reported it, or null for a project without lint tasks. */
internal val ProjectWiring.lint: LintWiring?
    get() = section(LintSections.id) as LintWiring?

/** Reads the Android lint a project reported. */
internal object LintSections : SectionParser {
    override val id: String = "lint"

    override fun project(section: JsonObject, sharing: Sharing): LintWiring {
        val report = section.reported<LintReport>()
        return LintWiring(
            agp = report.agp?.let(sharing::text),
            version = report.version?.let(sharing::text),
            checks = sharing.texts(report.checks),
            config = report.config?.let(sharing::text),
            baseline = report.baseline?.let(sharing::text),
            variants = report.variants.mapValues { (_, tasks) -> sharing.texts(tasks) },
            groovy = sharing.texts(report.groovy),
            classpath = sharing.jars(report.classpath),
            unable = report.unable,
            dependencies = report.dependencies,
        )
    }
}

@Serializable
private class LintReport @SkippedByGeneratedSerializer constructor() {
    val agp: String? = null
    val version: String? = null
    val checks: List<String> = emptyList()
    val config: String? = null
    val baseline: String? = null
    val variants: Map<String, List<String>> = emptyMap()
    val groovy: List<String> = emptyList()
    val classpath: List<String> = emptyList()
    val unable: String? = null
    val dependencies: Boolean = false
}
