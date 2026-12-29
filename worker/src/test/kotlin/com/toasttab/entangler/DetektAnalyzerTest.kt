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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SOURCE = "app/src/main/kotlin/A.kt"

private val fetched: Path = Files.createTempDirectory("fetched").toRealPath()
private val CLI = fetched.resolve("detekt-cli-2.0.0.jar").also { it.writeText("") }
private const val RULE_JAR = "rules/build/libs/rules.jar"

/** A sync report for the `app` project, with [resolved] describing the jars detekt runs from. */
private fun app(configs: String, resolved: String = """"classpath": ["$CLI"]"""): String =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {"detekt": {"version": "2.0.0", "plugins": [], $resolved, "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": [$configs], "sources": [{"path": "app/src/main/kotlin"}]}
    ]}}}"""

class DetektAnalyzerTest {
    private fun plan(
        configs: String,
        present: List<String>,
        resolved: String = """"classpath": ["$CLI"]""",
        rootProject: String = ROOT_PROJECT,
        jars: Map<String, Boolean> = emptyMap(),
    ): Plan {
        val engine = SyncedEngine(rootProject, app(configs, resolved))
        present.forEach { engine.synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText("") }
        jars.forEach { (jar, whole) ->
            val built = jarOf(engine.synced.main.resolve(jar).also { it.parent.createDirectories() }, "a rule")
            if (!whole) {
                built.writeBytes(built.readBytes().let { it.copyOf(it.size / 2) })
            }
        }
        val tools = Loaders(DetektSettings::class.java)
        return DetektAnalyzer(false, engine.host, tools).plan(engine.target(SOURCE, "class A\n"))
    }

    @Test
    fun `a task that names no config runs on detekt's own`() {
        assertThat(plan("", emptyList())).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `a task runs on the configs it names`() {
        val both = listOf("config/detekt.yml", "config/more.yml")

        assertThat(plan(""""config/detekt.yml", "config/more.yml"""", both)).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `detekt runs from the jars the build resolved, and its rules from those a worktree built or Gradle fetched`() {
        val resolved = """"classpath": ["$CLI"], "pluginClasspath": ["$RULE_JAR", "$CLI"]"""

        val built = plan("", emptyList(), resolved, jars = mapOf(RULE_JAR to true))
        val unbuilt = plan("", emptyList(), resolved) as Plan.Skip
        val named = plan("", emptyList(), resolved, ROOT_PROJECT.replace("{", """{"builders": {"$RULE_JAR": ":rules:jar"}, """)) as Plan.Skip

        assertThat(built).isInstanceOf(Plan.Run::class.java)
        assertThat(unbuilt.reason).isEqualTo("no worktree has built $RULE_JAR (the sync named no task that builds it)")
        assertThat(unbuilt.tasks).isEmpty()
        assertThat(named.reason).isEqualTo("no worktree has built $RULE_JAR (:rules:jar builds it)")
        assertThat(named.tasks).containsExactly(":rules:jar")
    }

    @Test
    fun `detekt is skipped while a jar the repository builds, of its rules or of detekt itself, is not whole, and says which`() {
        val partial = mapOf(RULE_JAR to false)

        val rules = plan("", emptyList(), """"classpath": ["$CLI"], "pluginClasspath": ["$RULE_JAR"]""", jars = partial) as Plan.Skip
        val tool = plan("", emptyList(), """"classpath": ["$CLI", "$RULE_JAR"]""", jars = partial) as Plan.Skip

        assertThat(rules.reason).isEqualTo("$RULE_JAR is not a whole jar, as while its build writes it: check the file again once it is built")
        assertThat(rules.reason).isEqualTo(tool.reason)
    }

    @Test
    fun `detekt is skipped when a jar the build resolved is gone, or Gradle resolved none, and says why`() {
        val gone = fetched.resolve("gone.jar")

        val missing = plan("", emptyList(), """"classpath": ["$CLI", "$gone"]""") as Plan.Skip
        val rules = plan("", emptyList(), """"classpath": ["$CLI"], "pluginClasspath": ["$gone"]""") as Plan.Skip
        val unable = plan("", emptyList(), """"unable": "Could not find dev.detekt:detekt-cli:2.0.0."""") as Plan.Skip
        val unreported = plan("", emptyList(), """"classpath": []""") as Plan.Skip

        assertThat(missing.reason).isEqualTo("$gone is gone, a jar of detekt: sync again")
        assertThat(rules.reason).isEqualTo("$gone is gone, a jar of detekt's rules: sync again")
        assertThat(unable.reason).isEqualTo("Gradle could not resolve detekt's jars: Could not find dev.detekt:detekt-cli:2.0.0.")
        assertThat(unreported.reason).isEqualTo("the build was synced before a sync reported detekt's jars: sync again")
    }

    @Test
    fun `a changed file of a module the target uses is read when that module's main classes are compiled from it`() {
        val core = """{"path": ":core", "dir": "core", "main": ["core/src/androidMain/kotlin", "core/src/commonMain/kotlin"]}"""

        assertThat(readsChanged("core/src/commonMain/kotlin/B.kt", core)).isTrue()
        assertThat(readsChanged("core/src/androidMain/kotlin/B.kt", core)).isTrue()
        assertThat(readsChanged("core/src/iosMain/kotlin/B.kt", core)).isFalse()
        assertThat(readsChanged("core/src/commonTest/kotlin/B.kt", core)).isFalse()
        assertThat(readsChanged("core/src/main/kotlin/B.kt", """{"path": ":core", "dir": "core"}""")).isTrue()
    }

    /** Whether the plan for a file of `app`, which uses `core` as [core] reports it, changes with the content of the uncommitted [changed]. */
    private fun readsChanged(changed: String, core: String): Boolean {
        val synced = SyncedRepository()
        val typed =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": ["app/build/model"]}, "sections": {"detekt": {
                "version": "2.0.0", "classpath": ["$CLI"], "tasks": [
                {"name": "detektMain", "typed": true, "checked": true, "sources": [{"path": "app/src/main/kotlin"}]}]}}}"""
        synced.report(synced.main, ROOT_PROJECT, typed, emptyMap())
        synced.main.resolve("reported/%core.json").writeText(core)
        val model = synced.main.resolve("app/build/model").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="LIBRARY" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve("debug-artifact-dependencies.xml").writeText("""<dependencies><compile roots="core"/></dependencies>""")
        model.resolve("debug-artifact-libraries.xml").writeText("""<libraries><library name="core" project=":core"/></libraries>""")
        model.resolve("debug.xml").writeText(
            """<variant package="app" minSdkVersion="26" targetSdkVersion="36"><sourceProviders>
               <sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders><artifact classOutputs="build/classes" type="MAIN"/></variant>"""
        )
        val file = synced.main.resolve(changed).also { it.parent.createDirectories() }
        val analyzer = DetektAnalyzer(true, hostOver(synced.home, synced.worktree), Loaders(DetektSettings::class.java))

        fun plan(content: String): String {
            file.writeText(content)
            return (analyzer.plan(Target(synced.worktree, SOURCE, "class A\n")) as Plan.Run).fingerprint
        }
        return plan("class B\n") != plan("class B(val more: Int)\n")
    }

    @Test
    fun `a task is skipped when the checkout lacks a config it names`() {
        val skipped = plan(""""config/detekt.yml", "config/more.yml"""", listOf("config/detekt.yml")) as Plan.Skip

        assertThat(skipped.reason).endsWith("config/more.yml is gone, a config of detekt")
    }
}
