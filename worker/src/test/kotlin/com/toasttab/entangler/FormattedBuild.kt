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

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.workspace.ProjectReport
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import kotlinx.serialization.json.JsonObject
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal val KTLINT: String = System.getProperty("entangler.ktlint")

internal const val RULES = "com.example:rules:1.0"

/** The license header of a [FormattedBuild], which Spotless fills with a year. */
internal const val HEADER = "# Copyright (c) \$YEAR Example\n"

/** What a [FormattedBuild] prints each time Gradle configures it. */
internal const val CONFIGURED = "configured the fixture"

/**
 * Publishes [group]:[name]:[version] into the Maven repository at [repository] with the file at [artifact] under the name [file],
 * or with an empty jar when there is none. [needs] are the coordinates it depends on.
 */
internal fun publish(
    repository: Path,
    group: String,
    name: String,
    version: String,
    artifact: Path?,
    needs: List<String>,
    file: String = "$name-$version.jar"
) {
    val directory = repository.resolve("${group.replace('.', '/')}/$name/$version").createDirectories()
    val needed =
        needs.joinToString("") { coordinate ->
            val (neededGroup, neededName, neededVersion) = coordinate.split(':')
            "\n    <dependency><groupId>$neededGroup</groupId><artifactId>$neededName</artifactId><version>$neededVersion</version></dependency>"
        }
    directory.resolve("$name-$version.pom").writeText(
        """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$group</groupId>
  <artifactId>$name</artifactId>
  <version>$version</version>
  <dependencies>$needed
  </dependencies>
</project>
"""
    )
    val published = directory.resolve(file)
    if (artifact == null) {
        JarOutputStream(published.outputStream()).close()
    } else {
        Files.createSymbolicLink(published, artifact)
    }
}

/**
 * A Maven repository in a directory of its own that publishes ktlint as this build fetched it, each jar under a name of its own,
 * so that a build resolves ktlint from it without a network.
 */
internal val ktlintRepository: Path by lazy {
    val repository = Files.createTempDirectory("ktlint-repository").toRealPath()
    val jars = System.getProperty("entangler.ktlintJars").split(File.pathSeparator).map(Path::of)
    val cli = jars.first { it.name == "ktlint-cli-$KTLINT.jar" }
    val others = jars - cli
    others.forEachIndexed { index, jar -> publish(repository, "fetched", "jar$index", "1", jar, emptyList()) }
    publish(repository, "com.pinterest.ktlint", "ktlint-cli", KTLINT, cli, others.indices.map { "fetched:jar$it:1" })
    repository
}

internal val DETEKT_VERSION: String = System.getProperty("entangler.detekt")

/**
 * A Maven repository in a directory of its own that publishes detekt's command line as this build fetched it, each jar under a
 * name of its own, so that a build resolves the detekt its plugin runs from it without a network.
 */
internal val detektRepository: Path by lazy {
    val repository = Files.createTempDirectory("detekt-repository").toRealPath()
    val jars = System.getProperty("entangler.detektJars").split(File.pathSeparator).map(Path::of)
    val cli = jars.first { it.name == "detekt-cli-$DETEKT_VERSION.jar" }
    val others = jars - cli
    others.forEachIndexed { index, jar -> publish(repository, "fetched.detekt", "jar$index", "1", jar, emptyList()) }
    publish(repository, "dev.detekt", "detekt-cli", DETEKT_VERSION, cli, others.indices.map { "fetched.detekt:jar$it:1" })
    repository
}

/**
 * A build whose root project is a Kotlin project that runs detekt and, through Spotless, ktlint with [ruleSet], a limit on line
 * length that the build sets and a rule that its `.editorconfig` turns off. A second format tidies text files and a third puts
 * [HEADER] on others. Its repositories
 * are [ktlintRepository] and a directory of its own that publishes `com.example:rules:1.0`. It also adds a jar to every
 * configuration named for Spotless, as builds did to hand Spotless a rule set before Spotless 8.5.0 stopped creating such
 * configurations. Its `other` project has Spotless and nothing else, so nothing has set up its format before a sync asks.
 */
internal class FormattedBuild(
    ruleSet: String
) {
    val root: Path = Files.createTempDirectory("formatted").toRealPath()

    /** Where a sync writes what the projects report. */
    val reported: Path = root.resolve("reported")

    init {
        root.resolve("settings.gradle").writeText("rootProject.name = 'fixture'\ninclude 'other'\n")
        root.resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
                id 'dev.detekt'
                id 'com.diffplug.spotless'
            }

            repositories {
                maven { url = uri('$ktlintRepository') }
                maven { url = uri('$detektRepository') }
                maven { url = uri('built') }
            }

            spotless {
                kotlin {
                    target 'src/**/*.kt'
                    ktlint('$KTLINT').editorConfigOverride(['max_line_length': 40]).customRuleSets(['$ruleSet'])
                }
                format 'notes', {
                    target 'notes/*.txt'
                    trimTrailingWhitespace()
                    endWithNewline()
                }
                format 'licensed', {
                    target 'licensed/*.txt'
                    licenseHeaderFile(file('header.txt'), '[a-z]')
                }
            }

            configurations.matching { it.name.startsWith('spotless') }.configureEach {
                dependencies.add(project.dependencies.create(files('hooked/rules.jar')))
            }

            println '$CONFIGURED'

            tasks.register('analyze') { dependsOn 'detekt', 'spotlessCheck' }
            tasks.register('everything') { dependsOn 'detekt', ':other:prepare' }
            """.trimIndent()
        )
        root.resolve("header.txt").writeText(HEADER)
        root.resolve(".editorconfig").writeText("root = true\n\n[*.kt]\nktlint_standard_filename = disabled\n")
        root.resolve("other").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'com.diffplug.spotless'
            }

            spotless {
                format 'lists', {
                    target '*.list'
                    endWithNewline()
                }
            }

            tasks.register('prepare')
            """.trimIndent()
        )
        root.resolve("src/main/kotlin").createDirectories().resolve("A.kt").writeText("class A\n")
        publish(root.resolve("built"), "com.example", "rules", "1.0", null, emptyList())
    }

    /** Gradle running the sync script in this build, which writes into [reported]. */
    fun sync(vararg more: String): GradleRunner =
        syncOf(root, reported, *more)

    /** The text of every file the last sync wrote, by its path under [reported]. */
    fun reportedFiles(): Map<String, String> =
        Files.walk(reported).use { files ->
            files.filter(Files::isRegularFile).toList().associate { reported.relativize(it).toString() to it.readText() }
        }

    /** What the root project reported at the last sync. */
    fun rootProject(): ProjectWiring =
        WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%.json").readText())!!))

    /** What the `other` project reported at the last sync. */
    fun otherProject(): ProjectWiring =
        WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%other.json").readText())!!))

    /** The Spotless step the last sync wrote as [id]. */
    @Suppress("NoRawJson")
    fun state(id: String): JsonObject =
        parseObject(reported.resolve("shared/spotless/$id.json").readText())!!
}

/**
 * A [FormattedBuild] as a repository that a worker has synced: Gradle read the build once with the sync script, and the stand-in
 * for Gradle that the repository has reports what it read. What the build's repository publishes is not committed, as a jar a
 * build makes is not.
 */
internal class FormattedRepository {
    val build = FormattedBuild(RULES)
    val worktree = Worktree(build.root, Repo(build.root, Unwatched))
    val host: AnalyzerHost

    init {
        build.sync().build()
        commitSynced(build.root, "built/")
        host = hostOf(worktree)
    }

    /** Another checkout of the repository, at the same commit. */
    fun linked(): Worktree =
        linkedTo(build.root)

    /** [content] as the file at [relPath] of [checkout], which is also written there: ktlint is given a file that exists. */
    fun target(checkout: Worktree, relPath: String, content: String): Target {
        val file = checkout.root.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
        return Target(checkout, relPath, content)
    }
}

/** One synced repository for every test that only reads it or adds files of its own to it. */
internal val formatted: FormattedRepository by lazy { FormattedRepository() }
