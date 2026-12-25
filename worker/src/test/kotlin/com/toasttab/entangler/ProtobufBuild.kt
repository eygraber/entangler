package com.toasttab.entangler

import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.workspace.ProjectWiring
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import kotlinx.serialization.json.JsonObject
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal val BUF_VERSION: String = System.getProperty("entangler.buf")

/** buf's standard rules, as a build's configuration names them. */
internal const val STANDARD_RULES = "version: v2\nlint:\n  use:\n    - STANDARD\n"

/**
 * A message named [message] that follows buf's standard rules and is formatted as buf formats, in the package [name] of a file
 * at `acme/<name>/v1`.
 */
internal fun protobuf(name: String, message: String = "Item"): String =
    "syntax = \"proto3\";\n\npackage acme.$name.v1;\n\nmessage $message {\n  string name = 1;\n}\n"

/**
 * A Maven repository in a directory of its own that publishes the buf executable this build fetched and a buf configuration, so
 * that a build resolves both without a network.
 */
internal val bufRepository: Path by lazy {
    val repository = Files.createTempDirectory("buf-repository").toRealPath()
    val exe = Path.of(System.getProperty("entangler.bufExe"))
    publish(repository, "build.buf", "buf", BUF_VERSION, exe, emptyList(), exe.name)
    val configuration = Files.createTempFile("buf-configuration", ".yaml")
    configuration.writeText(STANDARD_RULES)
    publish(repository, "com.example", "buf-configuration", "1", configuration, emptyList(), "buf-configuration-1.yaml")
    repository
}

/**
 * A build with three projects that run buf, each with one protobuf file that buf has nothing to say about.
 *
 * `service` is set up as a convention plugin sets a project up: it has the protobuf plugin, the buf plugin lints it under a
 * configuration that a repository publishes, and Spotless formats it with the executable the buf plugin resolves. `local` has
 * the protobuf plugin too, and the buf plugin lints and formats it under the `buf.yaml` beside it. `schema` has the buf plugin
 * alone, which lints and formats what is under the project's directory under the `buf.yaml` there.
 */
internal class ProtobufBuild {
    val root: Path = Files.createTempDirectory("protobuf").toRealPath()

    /** Where a sync writes what the projects report. */
    val reported: Path = root.resolve("reported")

    init {
        val resolving =
            """
            repositories {
                maven { url = uri('$bufRepository') }
            }

            buf {
                toolVersion = '$BUF_VERSION'
            }
            """.trimIndent()
        root.resolve("settings.gradle").writeText("rootProject.name = 'protobuf'\ninclude 'service', 'local', 'schema'\n")
        root.resolve("build.gradle").writeText("// no project of its own\n")
        root.resolve("service").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'com.google.protobuf'
                id 'build.buf'
                id 'com.diffplug.spotless'
            }

            $resolving

            buf {
                enforceFormat = false
            }

            dependencies {
                buf 'com.example:buf-configuration:1@yaml'
            }

            spotless {
                protobuf {
                    def exe = configurations.getByName('bufTool').singleFile
                    if (!exe.canExecute()) {
                        exe.setExecutable(true)
                    }
                    buf('$BUF_VERSION').pathToExe(exe.absolutePath)
                    target 'src/**/*.proto'
                }
            }
            """.trimIndent()
        )
        root.resolve("local").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'com.google.protobuf'
                id 'build.buf'
            }

            $resolving
            """.trimIndent()
        )
        root.resolve("local/buf.yaml").writeText(STANDARD_RULES)
        root.resolve("schema").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'build.buf'
            }

            $resolving
            """.trimIndent()
        )
        root.resolve("schema/buf.yaml").writeText(STANDARD_RULES)
        root.resolve("service/src/main/proto/acme/service/v1").createDirectories().resolve("item.proto").writeText(protobuf("service"))
        root.resolve("local/src/main/proto/acme/local/v1").createDirectories().resolve("item.proto").writeText(protobuf("local"))
        root.resolve("schema/acme/schema/v1").createDirectories().resolve("item.proto").writeText(protobuf("schema"))
    }

    /** Gradle running the sync script in this build, which writes into [reported]. */
    fun sync(): GradleRunner =
        GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath(System.getProperty("entangler.syncPlugins").split(File.pathSeparator).map(::File))
            .withArguments(
                "-I",
                System.getProperty("entangler.syncScript"),
                "entanglerModel",
                "-Dentangler.out=$reported",
                "-Dentangler.root=$root",
                "-q"
            )

    /** What the project named [name] reported at the last sync. */
    fun project(name: String): ProjectWiring =
        WiringReader().project("", parseObject(reported.resolve("%$name.json").readText())!!)

    /** The Spotless step the last sync wrote as [id]. */
    fun state(id: String): JsonObject =
        parseObject(reported.resolve("states/$id.json").readText())!!
}

/**
 * A [ProtobufBuild] as a repository that a worker has synced: Gradle read the build once with the sync script, and the stand-in
 * for Gradle that the repository has reports what it read.
 */
internal class ProtobufRepository {
    val build = ProtobufBuild()
    val worktree = Worktree(build.root, Repo(build.root))
    val host: Host

    init {
        val root = build.root
        build.sync().build()
        root.resolve("gradlew").writeText(GRADLE_STAND_IN)
        root.resolve("gradlew").toFile().setExecutable(true)
        root.resolve(".gitignore").writeText("reported/\nruns\n.gradle/\nbuild/\n")
        git(root, listOf("init", "--quiet"))
        git(root, listOf("add", "."))
        git(root, listOf("commit", "--quiet", "-m", "first"))
        root.resolve("$EXTRACTED/acme/shared/v1").createDirectories().resolve("shared.proto").writeText(protobuf("shared", "Shared"))
        val home = Home(Files.createTempDirectory("protobuf-home").toRealPath())
        listOf(home.logs, home.scratch).forEach { it.createDirectories() }
        host = hostOver(home, worktree)
    }

    /** Another checkout of the repository, at the same commit, in which nothing is built. */
    fun linked(): Worktree {
        val linked = Files.createTempDirectory("protobuf-linked").toRealPath().resolve("checkout")
        git(build.root, listOf("worktree", "add", "--quiet", "--detach", linked.toString()))
        return Worktree(linked, Repo(build.root))
    }

    /** [content] as the file at [relPath] of [checkout], which is left as it is on disk. */
    fun target(relPath: String, content: String, checkout: Worktree = worktree): Target =
        Target(checkout, relPath, content)

    /** The protobuf the build has in the project named [name]. */
    fun item(name: String): String =
        if (name == "schema") "schema/acme/schema/v1/item.proto" else "$name/src/main/proto/acme/$name/v1/item.proto"

    /** The executable the build resolved, by the name the repository publishes it under. */
    fun exeName(): String =
        Path.of(System.getProperty("entangler.bufExe")).name
}

/** Where a build of `service` extracts the protobuf of its dependencies, which the fixture has `acme/shared/v1/shared.proto` in. */
internal const val EXTRACTED = "service/build/extracted-include-protos/main"

/** One synced repository for every test that only reads it or adds files of its own to it. */
internal val protobufRepository: ProtobufRepository by lazy { ProtobufRepository() }
