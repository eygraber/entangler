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

import com.google.common.truth.Truth.assertThat
import org.gradle.api.file.SourceDirectorySet
import org.junit.jupiter.api.Test

class MultiplatformTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `a multiplatform project reports what it compiles its main classes from for Android`() {
        val jvm = Target("jvm", compilation("main", "jvmMain", "commonMain"))
        val android = Target("androidJvm", compilation("hostTest", "commonTest"), compilation("main", "androidMain", "commonMain"))
        val ios = Target("native", compilation("main", "iosMain", "commonMain"))
        project.extensions.add("kotlin", Extension(listOf(ios, jvm, android)))

        assertThat(checkout.reported()["main"]).isEqualTo(listOf("src/androidMain/kotlin", "src/commonMain/kotlin"))
    }

    @Test
    fun `a multiplatform project without an Android target reports what it compiles for the JVM`() {
        val ios = Target("native", compilation("main", "iosMain"))
        project.extensions.add("kotlin", Extension(listOf(ios, Target("jvm", compilation("main", "jvmMain")))))

        assertThat(checkout.reported()["main"]).isEqualTo(listOf("src/jvmMain/kotlin"))
    }

    @Test
    fun `a project that compiles for neither, or is not multiplatform, reports none`() {
        val single = checkout.reported()
        project.extensions.add("kotlin", Extension(listOf(Target("native", compilation("main", "iosMain")))))

        assertThat(single["main"]).isNull()
        assertThat(checkout.reported()["main"]).isNull()
    }

    private fun compilation(name: String, vararg sourceSets: String): Compiled =
        Compiled(
            name,
            sourceSets.map { set -> SourceSet(project.objects.sourceDirectorySet(set, set).also { it.srcDir("src/$set/kotlin") }) }
        )

    /** These stand in for what the Kotlin plugin declares of a multiplatform project, by the names of its properties. */
    class Extension(
        val targets: List<Target>
    )

    class Target(
        val platformType: String,
        vararg declared: Compiled
    ) {
        val compilations: List<Compiled> = declared.toList()
    }

    class Compiled(
        val compilationName: String,
        val allKotlinSourceSets: List<SourceSet>
    )

    class SourceSet(
        val kotlin: SourceDirectorySet
    )
}
