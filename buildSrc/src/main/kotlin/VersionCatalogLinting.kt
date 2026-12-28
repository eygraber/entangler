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

import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/** Formats the version catalog at [path], under the project's directory, through Spotless, under the license header. */
fun Project.lintVersionCatalog(path: String) {
    pluginManager.apply("com.diffplug.spotless")

    configure<SpotlessExtension> {
        toml {
            target(path)
            versionCatalog()
            hashCommentedLicenseHeader(this@lintVersionCatalog)
        }
    }
}
