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
import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.REBUILDING
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.NO_SCRIPT
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.StoredModel
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.Executor
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val MODEL =
    """{
  "projects": [
    {"path": ":app", "dir": "app", "classes": ["app/build/classes"], "offers": [["app/build/jar/debug/classes.jar"]], "compiles": ["compileDebugKotlin", "compileDebugTestFixturesKotlin", "compileDebugUnitTestKotlin"], "compile": {"models": ["app/build/model/debug", "app/build/model/debugUnitTest", "app/build/model/debugTestFixtures", "app/build/model/release"]}},
    {"path": ":lib", "dir": "lib", "classes": ["lib/build/classes"], "offers": [["lib/build/jar/debug/classes.jar", "lib/build/jar/debug/R.jar"]],
     "compile": {"models": ["lib/build/model/debug"]}},
    {"path": ":plain", "dir": "plain", "classes": ["plain/build/classes"], "offers": [["plain/build/libs/plain.jar"]]},
    {"path": ":extra", "dir": "extra", "classes": ["extra/build/classes"], "offers": [["extra/build/libs/extra.jar"]]}
  ]
}"""

private const val COMPILED = 1_700_000_000_000L
private const val FIXTURES = ":@@:app::debug::testFixtures"

private class Checkout(
    libraries: String = "",
    compiles: String = "",
    generates: String = ""
) {
    val root: Path = Files.createTempDirectory("module-models").toRealPath()
    val worktree = Worktree(root, Repo(root, Unwatched))
    val added: Path = file("external/added.jar", COMPILED)
    val shipped: Path = file("external/later/lint.jar", COMPILED)
    val model =
        MODEL
            .replace(""""compile": {"models": ["app/""", """"compile": {$libraries"models": ["app/""")
            .replace(""""compileDebugUnitTestKotlin"]""", """"compileDebugUnitTestKotlin"$compiles], "generates": [$generates]""")
            .replace("ADDED", added.toString())
            .replace("SHIPPED", shipped.toString())
    val wiring =
        Wiring(listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(model)!!)), emptyList(), builtIn, { NO_SCRIPT }) { Instant.EPOCH }
    val external: Path = file("external/external.jar", COMPILED)
    val packaged: Path = file("external/packaged/R.jar", COMPILED)
    var preferred = emptyList<String>()
    var time: Instant = Instant.ofEpochMilli(COMPILED)
    val models = ModuleModels(Duration.ZERO, Runnable::run, { time }, { preferred }) { wiring }

    init {
        model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/java:src/main/kotlin:src/debug/kotlin:/elsewhere/generated"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
        )
        file("app/build/classes/META-INF/app.kotlin_module", COMPILED)
        file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED)
        file("lib/build/jar/debug/classes.jar", COMPILED + 1_000)
        file("lib/build/jar/debug/R.jar", COMPILED + 1_000)
        file("plain/build/classes/META-INF/plain.kotlin_module", COMPILED)
        file("plain/build/libs/plain.jar", COMPILED + 1_000)
        file("extra/build/classes/META-INF/extra.kotlin_module", COMPILED)
        file("extra/build/libs/extra.jar", COMPILED + 1_000)
    }

    /**
     * Writes a lint model for [module] whose variant file holds [variant]: its source providers and artifact. The model is of
     * the variant [of], which compiles against [roots]. The build makes a module of [type] of it, and its variant has [more]
     * attributes.
     */
    fun model(
        name: String,
        variant: String,
        module: String = "app",
        of: String = "debug",
        roots: String = ":@@:lib::debug,:@@:plain::debug,external",
        type: String = "LIBRARY",
        more: String = "",
        libraries: String = "",
    ) {
        val model = root.resolve("$module/build/model/$name").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="$type" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve("$of-artifact-dependencies.xml").writeText("""<dependencies><compile roots="$roots"/></dependencies>""")
        model.resolve("$of-artifact-libraries.xml").writeText(
            """<libraries>
              <library name=":@@:app::debug" project=":app"/>
              <library name=":@@:app::packaged" jars="$packaged"/>
              <library name=":@@:lib::debug" project=":lib"/>
              <library name=":@@:plain::debug" project=":plain"/>
              <library name="external" jars="$external"/>
              <library name="unused" jars="${root.resolve("external/unused.jar")}"/>
              <library name="ships checks" folder="${root.resolve("external/ships")}" lintJar="lint.jar" externalAnnotations="annotations.zip"/>
              <library name="ships none" folder="${root.resolve("external/plain")}" lintJar="lint.jar"/>
              <library name="annotated" folder="${root.resolve("external/annotated")}" externalAnnotations="annotations.zip"/>
              <library name="bare" folder="${root.resolve("external/bare")}" externalAnnotations="annotations.zip"/>
              $libraries
            </libraries>"""
        )
        model.resolve("$of.xml").writeText("""<variant package="app" minSdkVersion="26" targetSdkVersion="36" $more>$variant</variant>""")
    }

    fun file(relPath: String, modified: Long): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText("")
            Files.setLastModifiedTime(it, FileTime.fromMillis(modified))
        }

    /**
     * Writes the models of the module's unit tests and of its test fixtures, which the build compiles for a variant to
     * `build/out/<variant>TestFixtures/classes`. The tests compile against [libraries], whose jars are gone.
     */
    fun tested(vararg libraries: String) {
        model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders><artifact type="UNIT_TEST"/>""",
            roots = libraries.joinToString(","),
            libraries = libraries.joinToString("") { """<library name="$it" jars="${root.resolve("gone/$it.jar")}"/>""" },
        )
        model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/out/debugTestFixtures/classes" type="TEST_FIXTURES"/>""",
        )
    }

    /** Creates another worktree and registers it with the repository. */
    fun other(name: String = "other"): Path {
        val other = Files.createTempDirectory("module-models-$name").toRealPath()
        other.resolve(".git").createDirectories()
        root.resolve(".git/worktrees/$name").createDirectories().resolve("gitdir").writeText("$other/.git\n")
        return other
    }

    fun find(sources: String): ModuleClasspath? =
        models.find(worktree, "app", sources)

    fun find(): ModuleClasspath =
        find("src/main")!!

    fun entries(): List<String> =
        find().entries.map { root.relativize(it).toString() }
}

class ModuleModelsTest {
    @Test
    fun `a module on the classpath is the jars its build made`() {
        val checkout = Checkout()

        assertThat(checkout.entries())
            .containsExactly(
                "lib/build/jar/debug/classes.jar",
                "lib/build/jar/debug/R.jar",
                "plain/build/libs/plain.jar",
                "external/external.jar",
                "app/build/classes",
            )
            .inOrder()
        assertThat(checkout.find().friends.map { checkout.root.relativize(it).toString() }).containsExactly("app/build/classes")
    }

    @Test
    fun `a module is the kind its lint model names, with the manifests its build merges and where it merges them to`() {
        val library = Checkout()
        val application = Checkout()
        val manifests = "src/main/AndroidManifest.xml:src/debug/AndroidManifest.xml:/elsewhere/AndroidManifest.xml"
        application.model(
            "debug",
            """<sourceProviders><sourceProvider manifests="$manifests" javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
            type = "APP",
            more = """mergedManifest="build/merged/AndroidManifest.xml"""",
        )

        val built = application.find().manifest!!

        assertThat(library.find().library).isTrue()
        assertThat(library.find().manifest!!.sources).containsExactly("src/main/AndroidManifest.xml")
        assertThat(library.find().manifest!!.merged).isNull()
        assertThat(application.find().library).isFalse()
        assertThat(built.sources).containsExactly("src/main/AndroidManifest.xml", "src/debug/AndroidManifest.xml").inOrder()
        assertThat(built.merged).isEqualTo(application.root.resolve("app/build/merged/AndroidManifest.xml"))
        assertThat(built.root).isEqualTo(application.root)
    }

    @Test
    fun `a module its lint model names a plain JVM library is not Android, and has no manifest`() {
        val plain = Checkout()
        plain.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
            type = "JAVA_LIBRARY",
        )

        assertThat(plain.find().android).isFalse()
        assertThat(plain.find().manifest).isNull()
    }

    @Test
    fun `the libraries a sync found for a build script newer than the model come first on the classpath`() {
        val checkout = Checkout(""""libraries": {"main": ["project::plain", "project::extra", "ADDED", "/gone/missing.jar"], "test": []}, """)

        assertThat(checkout.entries().take(2)).containsExactly("extra/build/libs/extra.jar", "external/added.jar").inOrder()
        assertThat(checkout.entries()).containsAtLeast("external/external.jar", "app/build/classes")
        assertThat(checkout.entries().none { it.endsWith("missing.jar") }).isTrue()
    }

    @Test
    fun `the test fixtures of a project a sync found the sources to use are on the classpath where a build compiled them`() {
        val checkout = Checkout(""""libraries": {"main": ["fixtures::extra", "fixtures::plain"], "test": []}, """)
        checkout.file("extra/build/classesTestFixtures/Fixture.class", COMPILED)

        assertThat(checkout.entries()).contains("extra/build/classesTestFixtures")
        assertThat(checkout.entries().none { it.startsWith("plain/build/classesTestFixtures") }).isTrue()
    }

    @Test
    fun `a source set no lint model covers that uses its own module's test fixtures has them where a build compiled the variant's`() {
        val checkout = Checkout(""""libraries": {"behaviorTest": ["fixtures::app"]}, """)
        checkout.tested()
        val sources = checkout.root.resolve("app/src/testFixtures/kotlin").createDirectories()

        val before = checkout.find("src/behaviorTest")!!
        val classes = checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED).parent
        checkout.file("app/build/out/releaseTestFixtures/classes/Fixture.class", COMPILED)
        val after = checkout.find("src/behaviorTest")!!

        val fixtures = Unbuilt("app", "debug test fixtures", listOf(sources), ":app:compileDebugTestFixturesKotlin", "")
        assertThat(before.unbuilt).containsExactly(fixtures)
        assertThat(after.unbuilt).isEmpty()
        assertThat(after.entries.filter { it.startsWith(checkout.root.resolve("app/build/out")) }).containsExactly(classes)
        assertThat(checkout.find().unbuilt).isEmpty()
    }

    @Test
    fun `a source set no lint model covers compiles against its own compiled classes, and is named as not built without them`() {
        val checkout = Checkout(""""libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestJavaWithJavac"""")
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val sources = checkout.root.resolve("app/src/behaviorTest").createDirectories()

        val before = checkout.find("src/behaviorTest")!!
        val classes =
            checkout.file(
                "app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes/Generated.class",
                COMPILED
            ).parent
        val after = checkout.find("src/behaviorTest")!!

        val named = Unbuilt("app", "debugBehaviorTest classes", listOf(sources), ":app:compileDebugBehaviorTestJavaWithJavac", "")
        assertThat(before.unbuilt).containsExactly(named)
        assertThat(after.unbuilt).isEmpty()
        assertThat(after.entries).contains(classes)
        assertThat(Checkout(""""libraries": {"behaviorTest": []}, """).find("src/behaviorTest")!!.unbuilt).isEmpty()
    }

    @Test
    fun `a source set no lint model covers that is not built is one the build generates code for when a sync found a task that does`() {
        val libraries = """"libraries": {"behaviorTest": []}, """
        val compiles = """, "compileDebugBehaviorTestJavaWithJavac""""
        val main =
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>"""

        fun generated(generates: String): List<Boolean> {
            val checkout = Checkout(libraries, compiles, generates)
            checkout.model("debug", main)
            checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
            checkout.root.resolve("app/src/behaviorTest").createDirectories()
            return checkout.find("src/behaviorTest")!!.unbuilt.map { it.generated }
        }

        assertThat(generated(""""kspDebugBehaviorTestKotlin"""")).containsExactly(true)
        assertThat(generated(""""kaptGenerateStubsDebugKotlin", "kaptDebugBehaviorTestKotlin"""")).containsExactly(true)
        assertThat(generated(""""kspDebugKotlin", "kspDebugUnitTestKotlin", "kspReleaseBehaviorTestKotlin"""")).containsExactly(false)
        assertThat(generated("")).containsExactly(false)
    }

    @Test
    fun `unit tests and test fixtures that are not built are ones the build generates code for when a sync found a task that does`() {
        fun generated(generates: String): Map<String, Boolean> {
            val checkout = Checkout(generates = generates)
            checkout.tested(FIXTURES)
            return checkout.find("src/test")!!.unbuilt.associate { it.classes to it.generated }
        }

        assertThat(generated(""""kspDebugUnitTestKotlin", "kspDebugKotlin""""))
            .containsExactly("debug unit tests", true, "debug test fixtures", false)
        assertThat(generated(""""kaptDebugTestFixturesKotlin", "kspReleaseUnitTestKotlin""""))
            .containsExactly("debug unit tests", false, "debug test fixtures", true)
    }

    @Test
    fun `sources of a source set the build generates code for are told so whether or not it is built, and main sources never`() {
        val checkout = Checkout(generates = """"kspDebugUnitTestKotlin", "kaptDebugTestFixturesKotlin", "kspDebugKotlin"""")
        checkout.tested()
        checkout.root.resolve("app/src/test/kotlin").createDirectories()

        val unbuilt = checkout.find("src/test")!!
        checkout.file("app/build/kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes/Test.class", COMPILED)
        val built = checkout.find("src/test")!!

        val tests =
            Unbuilt("app", "debug unit tests", listOf(checkout.root.resolve("app/src/test/kotlin")), ":app:compileDebugUnitTestKotlin", "", true)
        assertThat(unbuilt.generates).isEqualTo(tests)
        assertThat(built.generates).isEqualTo(tests)
        assertThat(checkout.find("src/testFixtures")!!.generates?.classes).isEqualTo("debug test fixtures")
        assertThat(checkout.find().generates).isNull()
        assertThat(Checkout(generates = """"kspDebugKotlin"""").also { it.tested() }.find("src/test")!!.generates).isNull()
    }

    @Test
    fun `a built source set no lint model covers that the build generates code for is told so`() {
        val checkout =
            Checkout(
                """"libraries": {"behaviorTest": []}, """,
                """, "compileDebugBehaviorTestJavaWithJavac"""",
                """"kspDebugBehaviorTestKotlin""""
            )
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val sources = checkout.root.resolve("app/src/behaviorTest").createDirectories()
        checkout.file("app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes/Generated.class", COMPILED)

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.unbuilt).isEmpty()
        assertThat(found.generates)
            .isEqualTo(Unbuilt("app", "debugBehaviorTest classes", listOf(sources), ":app:compileDebugBehaviorTestJavaWithJavac", "", true))
    }

    @Test
    fun `main classes that are not built are not said to be generated for`() {
        val checkout = Checkout(generates = """"kspDebugKotlin"""")
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders><artifact type="MAIN"/>"""
        )

        val unbuilt = checkout.find("src/main")!!.unbuilt

        assertThat(unbuilt.map { it.classes to it.generated }).containsExactly("debug classes" to false)
    }

    @Test
    fun `a source set no lint model covers takes the main model of the variant its compile tasks name, not the one this worktree wrote`() {
        val checkout = Checkout(""""libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestJavaWithJavac"""")
        val main = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>"""
        checkout.model("debug", """$main<artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""")
        val model = checkout.root.resolve("app/build/model/debug")
        val elsewhere = checkout.other().resolve("app/build/model/debug").createDirectories()
        model.listDirectoryEntries().forEach { Files.move(it, elsewhere.resolve(it.fileName.toString())) }
        checkout.model(
            "release",
            """$main<artifact classOutputs="build/kotlinc/release/compileReleaseKotlin/classes" type="MAIN"/>""",
            of = "release"
        )
        checkout.file("app/build/kotlinc/release/compileReleaseKotlin/classes/Main.class", COMPILED)
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val classes =
            checkout.file(
                "app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes/Generated.class",
                COMPILED
            ).parent

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.entries).contains(classes)
        assertThat(found.unbuilt).isEmpty()
    }

    @Test
    fun `a classpath says where it was read from and how many of its entries are there`() {
        val checkout = Checkout()
        val found = checkout.find()

        val described = found.described { it != checkout.external }

        assertThat(described).startsWith("${checkout.root.resolve("app/build/model/debug")} debug, 0 of 0 boot and ")
        assertThat(described).contains("${found.entries.size - 1} of ${found.entries.size} entries there, stamp ")
    }

    @Test
    fun `test fixtures this worktree compiled are found where a main model another worktree wrote says the module compiles to`() {
        val checkout = Checkout(""""libraries": {"behaviorTest": ["fixtures::app"]}, """)
        val main = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>"""
        checkout.model("debug", """$main<artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""")
        val model = checkout.root.resolve("app/build/model/debug")
        val elsewhere = checkout.other().resolve("app/build/model/debug").createDirectories()
        model.listDirectoryEntries().forEach { Files.move(it, elsewhere.resolve(it.fileName.toString())) }
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val classes = checkout.file("app/build/kotlinc/debugTestFixtures/compileDebugTestFixturesKotlin/classes/Fixture.class", COMPILED).parent

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.entries).contains(classes)
        assertThat(found.unbuilt).isEmpty()
    }

    @Test
    fun `multiplatform host tests compile against what a sync found for them, and are named as not built with their compile task`() {
        val checkout =
            Checkout(
                """"libraries": {"android": []}, "hostTests": {"sources": ["app/src/commonTest/kotlin", "app/src/androidHostTest/kotlin"],
                   "main": ["app/src/commonMain/kotlin"], "libraries": ["ADDED"], "classes": ["app/build/tests"], "task": "compileTests"}, """
            )
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/androidMain/kotlin:src/commonMain/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
        )
        val sources = checkout.root.resolve("app/src/commonTest/kotlin").createDirectories()

        val before = checkout.find("src/commonTest")!!
        val classes = checkout.file("app/build/tests/Fixture.class", COMPILED).parent
        val after = listOf("src/commonTest", "src/androidHostTest").map { checkout.find(it)!! }

        assertThat(before.unbuilt).containsExactly(Unbuilt("app", "Android host tests", listOf(sources), ":app:compileTests", ""))
        assertThat(before.entries).contains(checkout.added)
        after.forEach {
            assertThat(it.unbuilt).isEmpty()
            assertThat(it.entries).containsAtLeast(checkout.added, classes, checkout.root.resolve("app/build/classes"))
        }
        assertThat(checkout.find("src/commonMain")!!.entries).doesNotContain(classes)
        assertThat(checkout.find("src/androidDeviceTest")).isNull()
    }

    @Test
    fun `test fixtures compile against a project a sync found only them to use`() {
        val checkout = Checkout(""""libraries": {"testFixtures": ["project::extra"]}, """)
        checkout.tested()
        val extra = checkout.root.resolve("extra/build/libs/extra.jar")

        assertThat(checkout.find("src/testFixtures")!!.entries).contains(extra)
        assertThat(checkout.find().entries).doesNotContain(extra)
    }

    @Test
    fun `test fixtures a sync found are found beside main classes in a directory named for the task that compiles them`() {
        val checkout = Checkout(""""libraries": {"behaviorTest": ["fixtures::app"]}, """)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val classes = checkout.file("app/build/kotlinc/debugTestFixtures/compileDebugTestFixturesKotlin/classes/Fixture.class", COMPILED).parent

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.entries).contains(classes)
        assertThat(found.unbuilt).isEmpty()
    }

    @Test
    fun `test fixtures whose jar is gone are the classes this worktree compiled them to, with the sources written since`() {
        val checkout = Checkout()
        checkout.tested(FIXTURES)
        val classes = checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED).parent
        Files.setLastModifiedTime(classes, FileTime.fromMillis(COMPILED))
        checkout.file("app/src/testFixtures/kotlin/Old.kt", COMPILED - 1_000)
        val written = checkout.file("app/src/testFixtures/kotlin/New.kt", COMPILED + 1_000)

        val test = checkout.find("src/test")!!

        assertThat(test.entries).contains(classes)
        assertThat(test.stale).containsExactly(written)
        assertThat(test.unbuilt.map { it.classes }).containsExactly("debug unit tests")
    }

    @Test
    fun `of the models other worktrees wrote, one whose library jars are all there is taken before a newer one that names a jar that is gone`() {
        val checkout = Checkout()
        val model = checkout.root.resolve("app/build/model/debug")
        val whole = checkout.other("whole").resolve("app/build/model/debug")
        val broken = checkout.other("broken").resolve("app/build/model/debug")
        listOf(whole, broken).forEach { copy ->
            copy.createDirectories()
            model.listDirectoryEntries().forEach { Files.copy(it, copy.resolve(it.fileName.toString())) }
        }
        val libraries = broken.resolve("debug-artifact-libraries.xml")
        libraries.writeText(libraries.readText().replace(checkout.external.toString(), "/gone/external.jar"))
        Files.setLastModifiedTime(whole.resolve("module.xml"), FileTime.fromMillis(COMPILED))
        Files.setLastModifiedTime(broken.resolve("module.xml"), FileTime.fromMillis(COMPILED + 5_000))
        model.listDirectoryEntries().forEach(Files::delete)

        assertThat(checkout.find().entries).contains(checkout.external)
    }

    @Test
    fun `test fixtures this worktree has not built are those another worktree built, with the sources that differ from its own`() {
        val checkout = Checkout()
        val other = checkout.other()
        checkout.tested(FIXTURES)
        val classes = other.resolve("app/build/out/debugTestFixtures/classes").createDirectories()
        classes.resolve("Fixture.class").writeText("")
        Files.setLastModifiedTime(classes, FileTime.fromMillis(COMPILED))
        checkout.file("app/src/testFixtures/kotlin/Same.kt", COMPILED + 1_000)
        other.resolve("app/src/testFixtures/kotlin").createDirectories().resolve("Same.kt").writeText("")
        val changed = checkout.file("app/src/testFixtures/kotlin/Changed.kt", COMPILED + 1_000)
        other.resolve("app/src/testFixtures/kotlin/Changed.kt").writeText("class Changed")
        val added = checkout.file("app/src/testFixtures/kotlin/Added.kt", COMPILED + 1_000)

        val test = checkout.find("src/test")!!

        assertThat(test.entries).contains(classes)
        assertThat(test.stale).containsExactly(added, changed).inOrder()

        Files.setLastModifiedTime(changed, FileTime.fromMillis(COMPILED + 5_000))
        assertThat(checkout.find("src/test")!!.identity).isNotEqualTo(test.identity)
    }

    @Test
    fun `test fixtures built for another variant only are named as not built, with the task that compiles the variant asked for`() {
        val checkout = Checkout()
        checkout.tested(FIXTURES)
        val release = checkout.file("app/build/out/releaseTestFixtures/classes/Fixture.class", COMPILED).parent

        val test = checkout.find("src/test")!!

        assertThat(test.entries).doesNotContain(release)
        assertThat(test.unbuilt.map { it.classes to it.builder }).contains("debug test fixtures" to ":app:compileDebugTestFixturesKotlin")
    }

    @Test
    fun `test fixtures no worktree has built are named with their sources and the task a sync found to compile them`() {
        val checkout = Checkout()
        checkout.tested(FIXTURES, ":@@:plain::testFixtures")
        val sources = checkout.root.resolve("app/src/testFixtures/kotlin").createDirectories()

        val unbuilt = checkout.find("src/test")!!.unbuilt

        assertThat(unbuilt).containsExactly(
            Unbuilt("app", "debug unit tests", emptyList(), ":app:compileDebugUnitTestKotlin", ""),
            Unbuilt("app", "debug test fixtures", listOf(sources), ":app:compileDebugTestFixturesKotlin", ""),
            Unbuilt("plain", "test fixtures", emptyList(), null, "")
        )
    }

    @Test
    fun `a project whose jar is gone is what it offers, and one that offers nothing is named as not built`() {
        val checkout = Checkout()
        checkout.tested(":@@:extra::debug", ":@@:absent::debug", ":@@:app::debug")

        val test = checkout.find("src/test")!!

        assertThat(test.entries).contains(checkout.root.resolve("extra/build/libs/extra.jar"))
        assertThat(test.uses).containsAtLeast("extra", "absent")
        assertThat(test.unbuilt.map { it.module to it.classes }).containsExactly("app" to "debug unit tests", "absent" to "debug classes")
    }

    @Test
    fun `what a sync found is on the classpath of the next request, however lately the classpath was looked at`() {
        val before = Checkout()
        val after = Checkout(""""libraries": {"main": ["ADDED"], "test": []}, """)
        var wiring = before.wiring
        val models = ModuleModels(Duration.ofHours(1), Runnable::run, InstantSource.system(), { emptyList() }) { wiring }
        val unsynced = models.find(before.worktree, "app", "src/main")!!.entries
        wiring =
            Wiring(
                listOf(
                    WiringReader(builtIn.parsers)
                        .build("", StoredModel.read(after.model.replace(after.added.toString(), before.added.toString()))!!)
                ),
                emptyList(),
                builtIn,
                { NO_SCRIPT }
            ) { Instant.EPOCH }

        val synced = models.find(before.worktree, "app", "src/main")!!.entries

        assertThat(unsynced).doesNotContain(before.added)
        assertThat(synced).contains(before.added)
    }

    @Test
    fun `the lint checks libraries ship are those the lint model names that exist and those a sync found since`() {
        val modeled = Checkout()
        modeled.file("external/ships/lint.jar", COMPILED)
        val synced = Checkout(""""libraries": {"main": ["lint:SHIPPED", "lint:/gone/lint.jar"], "test": []}, """)
        synced.file("external/ships/lint.jar", COMPILED)

        assertThat(modeled.find().checks.map { modeled.root.relativize(it).toString() }).containsExactly("external/ships/lint.jar")
        assertThat(synced.find().checks.map { synced.root.relativize(it).toString() })
            .containsExactly("external/ships/lint.jar", "external/later/lint.jar")
            .inOrder()
        assertThat(synced.entries().none { it.endsWith("lint.jar") }).isTrue()
    }

    @Test
    fun `a source set no lint model covers compiles against what a sync found for it and the main sources' classpath`() {
        val checkout = Checkout(""""libraries": {"screenshotTest": ["project::extra", "ADDED"]}, """)

        val found = checkout.find("src/screenshotTestDebug")!!
        val entries = found.entries.map { checkout.root.relativize(it).toString() }

        assertThat(entries.take(2)).containsExactly("extra/build/libs/extra.jar", "external/added.jar").inOrder()
        assertThat(entries).containsAtLeast("external/external.jar", "app/build/classes")
        assertThat(found.modeled).isFalse()
        assertThat(found.test).isTrue()
        assertThat(found.sources.map { checkout.root.relativize(it).toString() }).contains("app/src/screenshotTestDebug")
        assertThat(checkout.find().modeled).isTrue()
        assertThat(checkout.find("src/androidTest")).isNull()
    }

    @Test
    fun `test sources compile against the module's compiled unit tests, which main sources do not`() {
        val checkout = Checkout()
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.model("debugUnitTest", """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders>""")
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/META-INF/app.kotlin_module", COMPILED)
        checkout.file("app/build/kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes/META-INF/app_debugUnitTest.kotlin_module", COMPILED)

        val tests = checkout.find("src/test")!!
        val compiled = "app/build/kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes"

        assertThat(tests.entries.map { checkout.root.relativize(it).toString() }).contains(compiled)
        assertThat(tests.friends.map { checkout.root.relativize(it).toString() }).contains(compiled)
        assertThat(checkout.entries()).doesNotContain(compiled)
    }

    @Test
    fun `sources that had no model are found as soon as a build has written one`() {
        val checkout = Checkout()
        assertThat(checkout.find("src/test")).isNull()

        checkout.model("debugUnitTest", """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders>""")

        assertThat(checkout.find("src/test")).isNotNull()
    }

    @Test
    fun `a module that compiled after its jar was made is its class directories`() {
        val checkout = Checkout()
        checkout.file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED + 5_000)

        val entries = checkout.entries()

        assertThat(entries).contains("lib/build/classes")
        assertThat(entries).doesNotContain("lib/build/jar/debug/classes.jar")
        assertThat(entries).contains("plain/build/libs/plain.jar")
    }

    @Test
    fun `a module without jars is its class directories`() {
        val checkout = Checkout()
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))

        assertThat(checkout.entries().first()).isEqualTo("lib/build/classes")
    }

    @Test
    fun `nothing rebuilt keeps the classpath`() {
        val checkout = Checkout()

        assertThat(checkout.find()).isSameInstanceAs(checkout.find())
    }

    @Test
    fun `a rebuilt jar names a new compiler session`() {
        val checkout = Checkout()
        val before = checkout.find()
        checkout.file("lib/build/jar/debug/R.jar", COMPILED + 9_000)

        val after = checkout.find()

        assertThat(after.entries).isEqualTo(before.entries)
        assertThat(after.identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `the module compiling again names a new compiler session`() {
        val checkout = Checkout()
        val before = checkout.find()
        checkout.file("app/build/classes/META-INF/app.kotlin_module", COMPILED + 9_000)

        assertThat(checkout.find().identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `a class deleted from, written again in or added to a package of the module's class directory names a new compiler session`() {
        val checkout = Checkout()
        val gone = checkout.file("app/build/classes/app/deep/Gone.class", COMPILED)
        checkout.file("app/build/classes/app/deep/Kept.class", COMPILED)
        val compiled = checkout.find()

        Files.delete(gone)
        val deleted = checkout.find()
        checkout.file("app/build/classes/app/deep/Kept.class", COMPILED + 9_000)
        val rewritten = checkout.find()
        checkout.file("app/build/classes/app/deep/Added.class", COMPILED)
        val added = checkout.find()

        assertThat(listOf(compiled, deleted, rewritten, added).map { it.identity }.distinct()).hasSize(4)
        assertThat(listOf(compiled, deleted, rewritten, added).map { it.entries }.distinct()).hasSize(1)
        assertThat(checkout.find()).isSameInstanceAs(added)
        assertThat(added.classes.current()).isTrue()
        assertThat(compiled.classes.current()).isFalse()
    }

    @Test
    fun `a classpath read again long after its class directories were written names the same compiler session`() {
        val checkout = Checkout()
        val written = checkout.find()

        checkout.time = Instant.now().plusSeconds(60)
        val settled = checkout.find()

        assertThat(settled.identity).isEqualTo(written.identity)
        assertThat(settled.classes).isNotEqualTo(written.classes)
        assertThat(settled.classes.current()).isTrue()
        assertThat(checkout.find()).isSameInstanceAs(settled)
    }

    @Test
    fun `a source set no lint model covers that a build compiled again without two of its classes names a new compiler session`() {
        val checkout = Checkout(""""libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestKotlin"""")
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/META-INF/app.kotlin_module", COMPILED)
        val suite = "app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes"
        checkout.file("$suite/META-INF/app_debugBehaviorTest.kotlin_module", COMPILED + 1_000)
        checkout.file("$suite/app/age/KeptTestKt.class", COMPILED + 1_000)
        val workflow = checkout.file("$suite/app/age/CameraWorkflowTestKt.class", COMPILED + 1_000)
        val scan = checkout.file("$suite/app/age/ScanTestKt.class", COMPILED + 1_000)
        val before = checkout.find("src/behaviorTest")!!

        Files.delete(workflow)
        Files.delete(scan)
        checkout.file("$suite/META-INF/app_debugBehaviorTest.kotlin_module", COMPILED + 9_000)
        val after = checkout.find("src/behaviorTest")!!

        assertThat(before.entries).contains(checkout.root.resolve(suite))
        assertThat(after.entries).isEqualTo(before.entries)
        assertThat(after.identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `a class deleted from the class directory of a module on the classpath names a new compiler session, for each variant`() {
        val checkout = Checkout(""""apart": {"from": "debug", "main": {"Release": {"lacks": [], "has": ["project::extra"]}}}, """)
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))
        Files.delete(checkout.root.resolve("extra/build/libs/extra.jar"))
        val offered = checkout.file("lib/build/classes/lib/deep/Gone.class", COMPILED)
        val gained = checkout.file("extra/build/classes/extra/deep/Gone.class", COMPILED)
        val usual = checkout.find()
        val release = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!

        Files.delete(offered)
        val without = checkout.find()
        val still = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!
        Files.delete(gained)
        val last = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!

        assertThat(usual.entries).contains(checkout.root.resolve("lib/build/classes"))
        assertThat(release.entries).contains(checkout.root.resolve("extra/build/classes"))
        assertThat(without.identity).isNotEqualTo(usual.identity)
        assertThat(listOf(release, still, last).map { it.identity }.distinct()).hasSize(3)
        assertThat(checkout.find()).isSameInstanceAs(without)
    }

    @Test
    fun `sources are linted for each variant a command asked lint for, on that variant's model when it is written`() {
        val checkout = Checkout()
        val models = checkout.root.resolve("app/build/model")

        fun asked(vararg variants: String): List<Path> {
            checkout.preferred = variants.toList()
            return checkout.models.asked(checkout.worktree, "app", "src/main").map { it.origin }
        }
        val unwritten = asked("Release")
        checkout.model(
            "release",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin:src/release/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
        )

        assertThat(unwritten).containsExactly(models.resolve("debug"))
        assertThat(asked("Release")).containsExactly(models.resolve("release"))
        assertThat(asked("Debug", "Release", "Staging")).containsExactly(models.resolve("debug"), models.resolve("release")).inOrder()
        assertThat(asked()).isEmpty()
        assertThat(checkout.find().origin).isEqualTo(models.resolve("debug"))
    }

    @Test
    fun `another variant compiles against the usual classpath without what a sync found only the usual variant to, and with what only it does`() {
        val checkout =
            Checkout(
                """"libraries": {"main": ["ADDED"], "test": []}, "apart": {"from": "debug", "main": {"Release":
                {"lacks": ["library:external", "library:lib:added", "project::plain", "ADDED"], "has": ["project::extra", "SHIPPED"]}}}, """
            )
        val usual = checkout.find()

        val release = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!

        assertThat(checkout.entries()).containsAtLeast("external/added.jar", "plain/build/libs/plain.jar", "external/external.jar")
        assertThat(release.entries.map { checkout.root.relativize(it).toString() })
            .containsExactly(
                "extra/build/libs/extra.jar",
                "external/later/lint.jar",
                "lib/build/jar/debug/classes.jar",
                "lib/build/jar/debug/R.jar",
                "app/build/classes",
            )
            .inOrder()
        assertThat(release.variant).isEqualTo("release")
        assertThat(release.friends).isEqualTo(usual.friends)
        assertThat(release.identity).isNotEqualTo(usual.identity)
        assertThat(checkout.models.of(checkout.worktree, "app", "src/main", "release")!!.stamp).isEqualTo(release.stamp)
    }

    @Test
    fun `a variant has no classpath of its own where a sync told nothing apart, for sources not every variant compiles, or when a jar is gone`() {
        val apart = """"apart": {"from": "debug", "main": {"Release": {"lacks": ["library:external"], "has": []}}}, """

        fun of(checkout: Checkout, sources: String = "src/main", variant: String = "Release"): ModuleClasspath? =
            checkout.models.of(checkout.worktree, "app", sources, variant)
        val told = Checkout(apart)
        told.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        assertThat(of(told)).isNotNull()
        assertThat(of(Checkout())).isNull()
        assertThat(of(told, variant = "Staging")).isNull()
        assertThat(of(told, sources = "src/debug")).isNull()
        assertThat(of(told, sources = "src/test")).isNull()
        assertThat(of(Checkout(apart.replace(""""from": "debug"""", """"from": "staging"""")))).isNull()
        assertThat(of(Checkout(apart.replace(""""has": []""", """"has": ["/gone/missing.jar"]""")))).isNull()
    }

    @Test
    fun `unit tests compile for another variant against what a sync told apart for the tests`() {
        val checkout =
            Checkout(""""apart": {"from": "debug", "test": {"Release": {"lacks": ["project::plain"], "has": []}}}, """)
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        val release = checkout.models.of(checkout.worktree, "app", "src/test", "Release")!!

        assertThat(release.test).isTrue()
        assertThat(release.entries.map { checkout.root.relativize(it).toString() }).doesNotContain("plain/build/libs/plain.jar")
        assertThat(release.entries).contains(checkout.external)
        assertThat(checkout.models.of(checkout.worktree, "app", "src/main", "Release")).isNull()
    }

    @Test
    fun `a model covers the source directories it names`() {
        val checkout = Checkout()

        assertThat(checkout.find("src/debug")).isNotNull()
        assertThat(checkout.find("src/test")).isNull()
        assertThat(checkout.find("src/testFixtures")).isNull()
        assertThat(checkout.find("elsewhere")).isNull()
    }

    @Test
    fun `test sources use the model that names them and see the module's main classes`() {
        val checkout = Checkout()
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin:src/sharedTest/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        val test = checkout.find("src/test")!!

        assertThat(test.test).isTrue()
        assertThat(checkout.find().test).isFalse()
        assertThat(test.origin).isEqualTo(checkout.root.resolve("app/build/model/debugUnitTest"))
        assertThat(test.friends).containsExactly(checkout.root.resolve("app/build/classes"))
        assertThat(checkout.find("src/sharedTest")).isNotNull()
    }

    @Test
    fun `test fixtures are not test sources and see their own compiled classes`() {
        val checkout = Checkout()
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/fixtures:build/missing" type="TEST_FIXTURES"/>""",
        )
        checkout.file("app/build/fixtures/META-INF/app_fixtures.kotlin_module", COMPILED)

        val fixtures = checkout.find("src/testFixtures")!!
        val friends = fixtures.friends.map { checkout.root.relativize(it).toString() }

        assertThat(fixtures.test).isFalse()
        assertThat(friends).containsExactly("app/build/classes", "app/build/fixtures").inOrder()
        assertThat(fixtures.entries.takeLast(2)).isEqualTo(fixtures.friends)

        checkout.file("app/build/fixtures/META-INF/app_fixtures.kotlin_module", COMPILED + 9_000)
        assertThat(checkout.find("src/testFixtures")!!.identity).isNotEqualTo(fixtures.identity)
    }

    @Test
    fun `sources are of the kind the model that covers them marks them as`() {
        val checkout = Checkout()
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/>
               <sourceProvider javaDirectories="src/androidTest/kotlin" androidTest="true"/>
               <sourceProvider javaDirectories="src/sharedTest/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>""",
        )
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/fixtures" type="TEST_FIXTURES"/>""",
        )

        val kinds = listOf("main", "test", "androidTest", "sharedTest", "testFixtures").map { checkout.find("src/$it")!!.facts.kind }

        assertThat(kinds)
            .containsExactly(
                SourceKind.MAIN,
                SourceKind.UNIT_TESTS,
                SourceKind.INSTRUMENTATION_TESTS,
                SourceKind.UNKNOWN_TEST,
                SourceKind.TEST_FIXTURES,
            )
            .inOrder()
    }

    @Test
    fun `sources are given the test and test-fixture directories their model lists, by kind`() {
        val checkout = Checkout()
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/java:src/test/kotlin" unitTest="true"/>
               <sourceProvider javaDirectories="src/androidTest/kotlin" androidTest="true"/>
               <sourceProvider javaDirectories="src/sharedTest/kotlin"/></testSourceProviders>
               <testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/>
               </testFixturesSourceProviders><artifact type="UNIT_TEST"/>""",
        )

        val app = checkout.root.resolve("app")

        val tests = checkout.find("src/test")!!.facts.tests
        val main = checkout.find().facts.tests

        assertThat(tests.unit.map { it.toString() }).containsExactly("$app/src/test/java", "$app/src/test/kotlin").inOrder()
        assertThat(tests.instrumented.map { it.toString() }).containsExactly("$app/src/androidTest/kotlin")
        assertThat(tests.fixtures.map { it.toString() }).containsExactly("$app/src/testFixtures/kotlin")
        assertThat(main.unit + main.instrumented + main.fixtures).isEmpty()
    }

    @Test
    fun `main and test sources are given the resource directories of the module's main sources and those its build generates into`() {
        val checkout = Checkout()
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin" resDirectories="src/main/res:src/debug/res"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN" generatedResourceFolders="build/generated/res"/>""",
        )
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" resDirectories="src/test/res" unitTest="true"/>
               </testSourceProviders><artifact type="UNIT_TEST"/>""",
        )

        val resources = checkout.find().facts.resources.map { checkout.root.relativize(it).toString() }
        val beside = checkout.find("src/test")!!.facts.resources.map { checkout.root.relativize(it).toString() }

        assertThat(resources).containsExactly("app/src/main/res", "app/src/debug/res", "app/build/generated/res").inOrder()
        assertThat(beside).containsExactly("app/src/main/res", "app/src/debug/res", "app/build/generated/res").inOrder()
    }

    @Test
    fun `lint is not given a module's resource classes for its tests, unless their model gives them`() {
        val checkout = Checkout()
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes:build/r/R.jar" type="MAIN"/>""",
        )
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders>
               <artifact type="UNIT_TEST"/>""",
            roots = ":@@:app::debug,:@@:lib::debug,:@@:plain::debug,external",
        )
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin"/></testFixturesSourceProviders>
               <artifact type="TEST_FIXTURES"/>""",
            roots = ":@@:app::packaged,:@@:lib::debug,:@@:plain::debug,external",
        )
        checkout.model(
            "release",
            """<testSourceProviders><sourceProvider javaDirectories="src/androidTest/kotlin" androidTest="true"/></testSourceProviders>
               <artifact classOutputs="build/device/R.jar" type="ANDROID_TEST"/>""",
            roots = ":@@:app::debug,:@@:lib::debug,:@@:plain::debug,external",
        )
        listOf("app/build/r/R.jar", "app/build/device/R.jar", "app/build/jar/debug/classes.jar").forEach { checkout.file(it, COMPILED + 1_000) }
        val withheld = { sources: String -> checkout.find(sources)!!.facts.withheld.map { checkout.root.relativize(it).toString() } }
        val fixtures = checkout.find("src/testFixtures")!!.entries.map { checkout.root.relativize(it).toString() }

        assertThat(checkout.entries()).containsAtLeast("app/build/r/R.jar", "lib/build/jar/debug/R.jar")
        assertThat(fixtures).containsAtLeast("external/packaged/R.jar", "app/build/r/R.jar")
        assertThat(withheld("src/main")).isEmpty()
        assertThat(withheld("src/test")).containsExactly("app/build/r/R.jar", "app/build/jar/debug/classes.jar")
        assertThat(withheld("src/testFixtures")).isEmpty()
        assertThat(withheld("src/androidTest")).isEmpty()
    }

    @Test
    fun `the annotation archives are those of the Android libraries on the classpath that are there`() {
        val checkout = Checkout()
        val archive = checkout.file("external/annotated/annotations.zip", COMPILED)
        checkout.file("external/ships/annotations.zip", COMPILED)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders><artifact classOutputs="build/classes" type="MAIN"/>""",
            roots = "external,annotated,bare",
        )

        assertThat(checkout.find().facts.annotations).containsExactly(archive)
    }

    @Test
    fun `a build that desugars the core library says so and lists what it desugars for main sources`() {
        val plain = Checkout().find().facts
        val checkout = Checkout()
        val listed = checkout.file("external/desugared.txt", COMPILED)
        val gone = checkout.root.resolve("external/gone.txt")
        checkout.model(
            "debug",
            """<buildFeatures coreLibraryDesugaring="true"/>
               <sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN" desugaredMethodsFiles="$listed:$gone"/>""",
        )
        checkout.model(
            "debugUnitTest",
            """<buildFeatures coreLibraryDesugaring="true"/>
               <testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders>
               <artifact type="UNIT_TEST" desugaredMethodsFiles="$listed"/>""",
        )

        val main = checkout.find().facts
        val test = checkout.find("src/test")!!.facts

        assertThat(listOf(plain.desugaring, main.desugaring, test.desugaring)).containsExactly(null, "full", "full").inOrder()
        assertThat(plain.backported).isEmpty()
        assertThat(main.backported).containsExactly(listed)
        assertThat(test.backported).isEmpty()
    }

    @Test
    fun `a module whose build moves where it compiles to is read from there`() {
        val checkout = Checkout()
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))
        val sources = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>"""
        checkout.model("debug", """$sources<artifact classOutputs="build/classes" type="MAIN"/>""", "lib")
        assertThat(checkout.entries()).contains("lib/build/classes")

        checkout.model("debug", """$sources<artifact classOutputs="build/moved" type="MAIN"/>""", "lib")
        Files.setLastModifiedTime(checkout.root.resolve("lib/build/model/debug/module.xml"), FileTime.fromMillis(COMPILED + 6_000))
        checkout.file("lib/build/moved/META-INF/lib.kotlin_module", COMPILED + 7_000)
        val entries = checkout.entries()

        assertThat(entries).contains("lib/build/moved")
        assertThat(entries).doesNotContain("lib/build/classes")
    }

    @Test
    fun `a module whose compiler marker has another name is still seen to compile again`() {
        val checkout = Checkout()
        checkout.find()
        Files.delete(checkout.root.resolve("app/build/classes/META-INF/app.kotlin_module"))
        checkout.file("app/build/classes/META-INF/app_debug.kotlin_module", COMPILED + 5_000)
        val renamed = checkout.find()

        checkout.file("app/build/classes/META-INF/app_debug.kotlin_module", COMPILED + 9_000)

        assertThat(checkout.find().identity).isNotEqualTo(renamed.identity)
    }

    @Test
    fun `a marker added to a class directory that was written long ago is seen at the next request`() {
        val checkout = Checkout()
        val holding = checkout.root.resolve("app/build/classes/META-INF")
        Files.setLastModifiedTime(holding, FileTime.fromMillis(COMPILED))
        checkout.time = Instant.ofEpochMilli(COMPILED + 60_000)
        val before = checkout.find()
        val again = checkout.find()

        checkout.file("app/build/classes/META-INF/app_release.kotlin_module", COMPILED + 9_000)

        assertThat(again.identity).isEqualTo(before.identity)
        assertThat(checkout.find().identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `a module compiled for the first time joins the classpath`() {
        val checkout = Checkout()
        Files.delete(checkout.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF"))
        Files.delete(checkout.root.resolve("plain/build/classes"))
        assertThat(checkout.entries().filter { it.startsWith("plain/") }).isEmpty()

        checkout.file("plain/build/classes/META-INF/plain.kotlin_module", COMPILED + 9_000)

        assertThat(checkout.entries()).contains("plain/build/classes")
    }

    @Test
    fun `a run whose tool fails after a jar on its classpath was rebuilt says to check again, whenever the classpath was last read`() {
        val notes =
            REFRESHERS.map { refresher ->
                val typed = TypedModule(refresher)
                typed.tools.reply = {
                    typed.built.file("lib/build/jar/debug/R.jar", COMPILED + 9_000)
                    error("a class changed while it was read")
                }
                runCatching { typed.run().note }.getOrElse { "thrown: ${it.message}" }
            }

        assertThat(notes.distinct()).containsExactly(REBUILDING.note)
    }

    @Test
    fun `a file checked after a build deleted a class of its module is checked again in a new compiler session, whenever the classpath was last read`() {
        val checked =
            REFRESHERS.map { refresher ->
                val typed = TypedModule(refresher)
                val gone = typed.built.file("app/build/classes/app/deep/Gone.class", COMPILED)
                typed.built.file("app/build/classes/app/deep/Kept.class", COMPILED)
                typed.tools.reply = {
                    Files.deleteIfExists(gone)
                    told()
                }
                listOf(typed.run(), typed.run(), typed.run()).map { it.note ?: it.outcome.name } +
                    typed.tools.requests.map { it.environment }.distinct().size
            }

        assertThat(checked.distinct()).containsExactly(listOf(REBUILDING.note, "OK", "OK", 2))
    }
}

private val REFRESHERS = listOf<(MutableList<Runnable>) -> Executor>({ _ -> Executor(Runnable::run) }, { queued -> Executor(queued::add) })

/**
 * detekt with type resolution over the `app` module of a [Checkout], whose classpath is read by a [ModuleModels] that looks
 * again on what [refresher] makes, with test-controlled tool responses.
 */
private class TypedModule(
    refresher: (MutableList<Runnable>) -> Executor
) {
    val built = Checkout()
    val tools = ScriptedTools<DetektSettings>(kept = 0)
    private val models = ModuleModels(Duration.ZERO, refresher(mutableListOf()), InstantSource.system(), { emptyList() }) { built.wiring }
    private val cli = Files.createTempFile("detekt-cli", ".jar")
    private val app =
        """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []},
            "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["$cli"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "sources": [{"path": "app/src/main/kotlin"}]}]}}}"""
    private val engine = SyncedEngine("""{"path": ":", "dir": "", "script": "build.gradle"}""", app)
    private val steered =
        object : Build by engine.host.build {
            override fun classpath(checkout: com.toasttab.entangler.analyzer.api.Checkout, module: String, sources: String) =
                models.find(built.worktree, module, sources)

            override fun reread(checkout: com.toasttab.entangler.analyzer.api.Checkout, module: String, sources: String) =
                models.reread(built.worktree, module, sources)
        }
    private val host =
        object : Host by engine.host {
            override val build = steered
        }
    private val analyzer = DetektAnalyzer(true, host, tools)

    /** What detekt says of a main source file of the module, planned now. */
    fun run(): Verdict =
        (analyzer.plan(engine.target("app/src/main/kotlin/app/A.kt", "package app\n\nclass A\n")) as Plan.Run).body()
}
