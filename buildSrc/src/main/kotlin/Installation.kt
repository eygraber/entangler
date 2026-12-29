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

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.kotlin.dsl.named

/** The usage of the configuration that offers the worker's distribution, an archive of an installation, to the projects that run one. */
const val INSTALLATION = "entangler-installation"

/** A configuration named [name] that resolves to the archive of the worker's distribution. */
fun Project.installationArchive(name: String): Configuration {
    val configuration =
        configurations.create(name) {
            isCanBeConsumed = false
            attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(INSTALLATION)) }
        }
    dependencies.add(name, dependencies.project(mapOf("path" to ":worker")))
    return configuration
}

/**
 * A configuration named [name] that resolves to the archive of llmposter's executable of the catalog's version for this
 * machine, or to nothing on a machine llmposter is not released for. llmposter answers a harness in a model's place in the
 * regression suite. It is a program of its own, under its own license, and is never packaged with entangler.
 */
fun Project.llmposterArchive(name: String): Configuration {
    val platform = if (System.getProperty("os.name").startsWith("Mac")) "darwin" else "linux"
    val chip = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "amd64"
    val configuration = configurations.create(name) { isCanBeConsumed = false }
    if ("$platform-$chip" != "darwin-amd64") {
        dependencies.add(name, "SkillDoAI:llmposter:${catalog.version("llmposter")}:$platform-$chip@tar.gz")
    }
    return configuration
}
