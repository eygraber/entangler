package com.toasttab.entangler

import com.toasttab.entangler.workspace.ProjectWiring
import com.toasttab.entangler.workspace.WiringReader
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val RULE_SET_POM =
    """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.example</groupId>
  <artifactId>rules</artifactId>
  <version>1.0</version>
  <dependencies>
    <dependency>
      <groupId>com.pinterest.ktlint</groupId>
      <artifactId>ktlint-rule-engine-core</artifactId>
      <version>1.8.0</version>
    </dependency>
    <dependency>
      <groupId>org.jetbrains.kotlin</groupId>
      <artifactId>kotlin-stdlib</artifactId>
      <version>2.4.10</version>
    </dependency>
  </dependencies>
</project>
"""

/**
 * A build whose root project is a Kotlin project that runs detekt and, through Spotless, ktlint with [ruleSet] and two overridden
 * properties. Its only repository is a directory that publishes `com.example:rules:1.0`, which depends on ktlint and the Kotlin
 * standard library. It also adds a jar to every configuration named for Spotless, as builds did to hand Spotless a rule set before
 * Spotless 8.5.0 stopped creating such configurations.
 */
private fun build(ruleSet: String): Path {
    val root = Files.createTempDirectory("sync-script").toRealPath()
    root.resolve("settings.gradle").writeText("rootProject.name = 'fixture'\ninclude 'other'\n")
    root.resolve("build.gradle").writeText(
        """
        plugins {
            id 'org.jetbrains.kotlin.jvm'
            id 'dev.detekt'
            id 'com.diffplug.spotless'
        }

        repositories {
            maven { url = uri('repo') }
        }

        spotless {
            kotlin {
                target 'src/**/*.kt'
                ktlint('1.8.0').editorConfigOverride(['max_line_length': 120, 'ktlint_standard_no-wildcard-imports': 'disabled']).customRuleSets(['$ruleSet'])
            }
        }

        configurations.matching { it.name.startsWith('spotless') }.configureEach {
            dependencies.add(project.dependencies.create(files('hooked/rules.jar')))
        }

        tasks.register('analyze') { dependsOn 'detekt', 'spotlessCheck' }
        tasks.register('everything') { dependsOn 'detekt', ':other:prepare' }
        """.trimIndent()
    )
    root.resolve("other").createDirectories().resolve("build.gradle").writeText("tasks.register('prepare')\n")
    root.resolve("src/main/kotlin").createDirectories().resolve("A.kt").writeText("class A\n")
    val published = root.resolve("repo/com/example/rules/1.0").createDirectories()
    published.resolve("rules-1.0.pom").writeText(RULE_SET_POM)
    JarOutputStream(published.resolve("rules-1.0.jar").outputStream()).close()
    return root
}

private fun runner(root: Path, vararg more: String): GradleRunner =
    GradleRunner.create()
        .withProjectDir(root.toFile())
        .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
        .withArguments(
            listOf(
                "-I",
                System.getProperty("entangler.syncScript"),
                "entanglerModel",
                "-Dentangler.out=${root.resolve("out")}",
                "-Dentangler.root=$root",
                "-q"
            ) +
                more
        )

private fun rootProject(root: Path): ProjectWiring =
    WiringReader().project("", parseObject(root.resolve("out/%.json").readText())!!)

private val synced: ProjectWiring by lazy {
    val root = build("com.example:rules:1.0")
    runner(root).build()
    rootProject(root)
}

class SyncScriptTest {
    @Test
    fun `ktlint is reported with the properties the build overrides`() {
        val ktlint = synced.ktlint!!

        assertEquals("1.8.0", ktlint.version)
        assertEquals(mapOf("max_line_length" to "120", "ktlint_standard_no-wildcard-imports" to "disabled"), ktlint.overrides)
        assertTrue(ktlint.covers("src/main/kotlin/A.kt"))
        assertFalse(ktlint.covers("other/src/main/kotlin/B.kt"))
    }

    @Test
    fun `a published rule set is the jar Gradle fetched, without ktlint or the Kotlin libraries it depends on`() {
        assertEquals(listOf("repo/com/example/rules/1.0/rules-1.0.jar"), synced.ktlint!!.rules)
    }

    @Test
    fun `a jar the build adds to configurations named for Spotless is no rule set, because Spotless resolves through none`() {
        assertFalse(synced.ktlint!!.rules.any { "hooked" in it }, synced.ktlint!!.rules.toString())
    }

    @Test
    fun `a rule set Gradle cannot fetch stays a coordinate, and fails a sync that did not try the network`() {
        val root = build("com.example:missing:1.0")

        runner(root).build()
        val offline = runner(root, "--offline").buildAndFail()

        assertEquals(listOf("com.example:missing:1.0"), rootProject(root).ktlint!!.rules)
        assertTrue("com.example:missing:1.0" in offline.output, offline.output)
    }

    @Test
    fun `the detekt task that check runs is told apart from the ones the plugin registers for each source set`() {
        val detekt = synced.detekt!!

        assertEquals(listOf("detekt"), detekt.plain.map { it.name })
        assertEquals(emptyList(), detekt.typed.map { it.name })
        assertEquals(setOf("detekt-tr"), synced.tasks["detektMain"])
    }

    @Test
    fun `a task that only runs analyzers is told apart from one that does other work`() {
        assertEquals(setOf("detekt"), synced.tasks["detekt"])
        assertEquals(setOf("ktlint"), synced.tasks["spotlessCheck"])
        assertEquals(setOf("detekt", "ktlint"), synced.tasks["analyze"])
        assertFalse("check" in synced.tasks)
        assertTrue(setOf("check", "build", "everything").all { it in synced.umbrellas }, synced.umbrellas.toString())
    }
}
