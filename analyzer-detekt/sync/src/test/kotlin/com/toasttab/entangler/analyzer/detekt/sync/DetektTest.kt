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

package com.toasttab.entangler.analyzer.detekt.sync

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.all
import com.toasttab.entangler.sync.at
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektExtension
import org.jetbrains.kotlin.gradle.tasks.CompilerPluginConfig
import org.jetbrains.kotlin.gradle.tasks.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.tasks.SubpluginOption
import org.junit.jupiter.api.Test
import java.nio.file.Files

class DetektTest {
    private val checkout = Checkout()
    private val project = checkout.project

    init {
        project.extensions.create("detekt", DetektExtension::class.java).toolVersion.set("2.0.0")
        project.configurations.create("detektPlugins")
        project.tasks.register("detekt", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.include("**/*.kt")
            it.exclude("**/generated/**")
            it.config.from("config/detekt.yml")
        }
    }

    @Test
    fun `a detekt task is reported with what it runs on and with`() {
        project.dependencies.add("detektPlugins", "io.nlopez.compose.rules:detekt:0.7.0")
        project.dependencies.add("detektPlugins", project.files("build/libs/rules.jar"))
        project.dependencies.add("detektPlugins", project.dependencies.project(mapOf("path" to ":")))

        val detekt = checkout.reported().at("sections").at("detekt")

        assertThat(detekt["version"]).isEqualTo("2.0.0")
        assertThat(detekt["plugins"]).isEqualTo(listOf("io.nlopez.compose.rules:detekt:0.7.0", "build/libs/rules.jar", "project::"))
        assertThat(detekt.all("tasks")).containsExactly(
            mapOf(
                "name" to "detekt",
                "typed" to false,
                "configs" to listOf("config/detekt.yml"),
                "baseline" to null,
                "buildUponDefaultConfig" to false,
                "jvmTarget" to null,
                "compiler" to null,
                "sources" to listOf(mapOf("path" to "src/main/kotlin")),
                "includes" to listOf("**/*.kt"),
                "excludes" to listOf("**/generated/**"),
                "checked" to false
            )
        )
        assertThat(checkout.reported().at("tasks")).containsExactly("detekt", listOf("detekt"))
    }

    @Test
    fun `a task with a classpath resolves types, and is reported with its baseline and what it sets`() {
        project.tasks.register("detektMain", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.libraries.from("build/classes")
            it.baseline.set(project.file("config/baseline.xml"))
            it.buildUponDefaultConfig.set(true)
            it.jvmTarget.set("21")
        }
        project.tasks.register("check") { it.dependsOn("detektMain") }

        val reported = checkout.reported()
        val typed = reported.at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }

        assertThat(typed["typed"]).isEqualTo(true)
        assertThat(typed["baseline"]).isEqualTo("config/baseline.xml")
        assertThat(typed["buildUponDefaultConfig"]).isEqualTo(true)
        assertThat(typed["jvmTarget"]).isEqualTo("21")
        assertThat(typed["checked"]).isEqualTo(true)
        assertThat(reported.at("tasks"))
            .containsExactly("detekt", listOf("detekt"), "detektMain", listOf("detekt-tr"), "check", listOf("detekt-tr"))
    }

    @Test
    fun `a task that resolves types is reported with what its sources are compiled with, the compiler plugins among it`() {
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("kotlin-parcelize-compiler-2.5.0.jar").toFile()
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) {
            it.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
            it.pluginClasspath.from(fetched, project.file("plugin/build/libs/plugin.jar"))
            it.pluginOptions.add(
                CompilerPluginConfig(
                    mapOf(
                        "app.plugin" to listOf(SubpluginOption("report", project.file("build/report").path), SubpluginOption("strict", "true"))
                    )
                )
            )
        }
        project.tasks.register("compileKotlin", KotlinCompile::class.java)
        project.tasks.register("compileOtherKotlin") { it.description = "not a Kotlin compile task" }
        listOf("detektDebug", "detektMain", "detektOther").forEach { name ->
            project.tasks.register(name, Detekt::class.java) {
                it.source("src/main/kotlin")
                it.libraries.from("build/classes")
            }
        }
        project.tasks.named("detektDebug", Detekt::class.java) {
            it.languageVersion.set("2.3")
            it.apiVersion.set("2.2")
            it.freeCompilerArgs.add("-Xcontext-parameters")
            it.optIn.add("kotlin.contracts.ExperimentalContracts")
            it.explicitApi.set("strict")
        }

        val tasks = checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

        assertThat(tasks.getValue("detektDebug")["jvmTarget"]).isNull()
        assertThat(tasks.getValue("detektDebug")["compiler"]).isEqualTo(
            mapOf(
                "languageVersion" to "2.3",
                "apiVersion" to "2.2",
                "arguments" to listOf("-Xcontext-parameters"),
                "optIn" to listOf("kotlin.contracts.ExperimentalContracts"),
                "explicitApi" to "strict",
                "plugins" to listOf(fetched.path, "plugin/build/libs/plugin.jar"),
                "pluginOptions" to listOf("plugin:app.plugin:report=<checkout>/build/report", "plugin:app.plugin:strict=true")
            )
        )
        assertThat(tasks.getValue("detektMain")["jvmTarget"]).isNull()
        assertThat(tasks.getValue("detektMain").at("compiler")["plugins"]).isEqualTo(emptyList<String>())
        assertThat(tasks.getValue("detektOther").at("compiler").keys).doesNotContain("plugins")
        assertThat(tasks.getValue("detekt")["compiler"]).isNull()
    }

    @Test
    fun `the Android target of a multiplatform project has the compiler plugins of the tasks the Android Gradle plugin names for it`() {
        listOf("Main", "HostTest").forEach { compilation ->
            project.tasks.register("compileAndroid$compilation", KotlinCompile::class.java) {
                it.pluginClasspath.from(project.file("plugin/$compilation.jar"))
            }
            project.tasks.register("detekt${compilation}Android", Detekt::class.java) {
                it.source("src/commonMain/kotlin")
                it.libraries.from("build/classes")
            }
        }

        val tasks = checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

        assertThat(tasks.getValue("detektMainAndroid").at("compiler")["plugins"]).isEqualTo(listOf("plugin/Main.jar"))
        assertThat(tasks.getValue("detektHostTestAndroid").at("compiler")["plugins"]).isEqualTo(listOf("plugin/HostTest.jar"))
    }

    @Test
    fun `compile tasks whose plugins come from configurations that declare the same are resolved once`() {
        val resolved = mutableListOf<String>()
        listOf("Debug", "Release", "Other").forEach { variant ->
            val plugins = project.configurations.create("plugins$variant")
            project.dependencies.add(plugins.name, if (variant == "Other") "app:other:1.0" else "app:plugin:1.0")
            plugins.incoming.beforeResolve { resolved += variant }
            project.tasks.register("compile${variant}Kotlin", KotlinCompile::class.java) { it.pluginClasspath.from(plugins) }
            project.tasks.register("detekt$variant", Detekt::class.java) {
                it.source("src/main/kotlin")
                it.libraries.from("build/classes")
            }
        }

        val tasks = checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

        assertThat(resolved).containsExactly("Debug", "Other")
        assertThat(tasks.getValue("detektRelease").at("compiler")["unable"]).isEqualTo(tasks.getValue("detektDebug").at("compiler")["unable"])
    }

    @Test
    fun `a compile task whose only plugin is the scripting plugin every compilation is given has no plugins, and none is resolved`() {
        val plugins = project.configurations.create("plugins")
        project.dependencies.add("plugins", "org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:2.5.0")
        project.tasks.register("compileKotlin", KotlinCompile::class.java) { it.pluginClasspath.from(plugins) }
        project.tasks.register("detektMain", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.libraries.from("build/classes")
        }

        val compiler = checkout.reported().at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }.at("compiler")

        assertThat(compiler["plugins"]).isEqualTo(emptyList<String>())
        assertThat(compiler["unable"]).isNull()
    }

    @Test
    fun `compiler plugins Gradle cannot resolve are reported as what it said, with the rest of what the sources are compiled with`() {
        project.tasks.register("compileKotlin", KotlinCompile::class.java) {
            it.pluginClasspath.from(project.provider<Any> { error("Could not find app:plugin:1.0.") })
        }
        project.tasks.register("detektMain", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.libraries.from("build/classes")
            it.optIn.add("app.Experimental")
        }

        val compiler = checkout.reported().at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }.at("compiler")

        assertThat(compiler["unable"] as String).endsWith("Could not find app:plugin:1.0.")
        assertThat(compiler["optIn"]).isEqualTo(listOf("app.Experimental"))
        assertThat(compiler.keys).doesNotContain("plugins")
    }

    @Test
    fun `the jars detekt and its plugins run from are those its task resolves, the ones in the checkout relative to it`() {
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("detekt-cli-2.0.0.jar").toFile()
        project.tasks.named("detekt", Detekt::class.java) {
            it.detektClasspath.from(fetched)
            it.pluginClasspath.from(fetched.resolveSibling("rules-0.7.0.jar"), project.file("build/libs/rules.jar"))
        }

        val detekt = checkout.reported().at("sections").at("detekt")

        assertThat(detekt["classpath"]).isEqualTo(listOf(fetched.path))
        assertThat(detekt["pluginClasspath"]).isEqualTo(listOf(fetched.resolveSibling("rules-0.7.0.jar").path, "build/libs/rules.jar"))
        assertThat(detekt["unable"]).isNull()
    }

    @Test
    fun `jars Gradle cannot resolve are reported as what it said, with the rest of the project's detekt`() {
        project.tasks.named("detekt", Detekt::class.java) {
            it.detektClasspath.from(project.provider<Any> { error("Could not find dev.detekt:detekt-cli:2.0.0.\nSearched nowhere") })
        }

        val detekt = checkout.reported().at("sections").at("detekt")

        assertThat(detekt["unable"] as String).endsWith("Could not find dev.detekt:detekt-cli:2.0.0.")
        assertThat(detekt["classpath"]).isNull()
        assertThat(detekt.all("tasks").map { it["name"] }).containsExactly("detekt")
    }

    @Test
    fun `a detekt task with no sources is not reported, and a project with none has no detekt`() {
        val other = checkout.child("other")
        other.tasks.register("detekt", Detekt::class.java)

        val reported = checkout.reported(other)

        assertThat(reported.at("sections")["detekt"]).isNull()
        assertThat(reported.at("tasks")).isEmpty()
    }
}
