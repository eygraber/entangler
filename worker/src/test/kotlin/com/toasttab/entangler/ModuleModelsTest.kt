package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.NO_SCRIPT
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.SourceKind
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val MODEL =
    """{
  "projects": [
    {"path": ":app", "dir": "app", "classes": ["app/build/classes"], "lint": {"models": ["app/build/model/debug", "app/build/model/debugUnitTest", "app/build/model/debugTestFixtures", "app/build/model/release"]}},
    {"path": ":lib", "dir": "lib", "classes": ["lib/build/classes"], "offers": [["lib/build/jar/debug/classes.jar", "lib/build/jar/debug/R.jar"]],
     "lint": {"models": ["lib/build/model/debug"]}},
    {"path": ":plain", "dir": "plain", "classes": ["plain/build/classes"], "offers": [["plain/build/libs/plain.jar"]]},
    {"path": ":extra", "dir": "extra", "classes": ["extra/build/classes"], "offers": [["extra/build/libs/extra.jar"]]}
  ]
}"""

private const val COMPILED = 1_700_000_000_000L

private class Checkout(
    libraries: String = ""
) {
    val root: Path = Files.createTempDirectory("module-models").toRealPath()
    val worktree = Worktree(root, Repo(root))
    val added: Path = file("external/added.jar", COMPILED)
    val shipped: Path = file("external/later/lint.jar", COMPILED)
    val model =
        MODEL.replace(""""lint": {"models": ["app/""", """"lint": {$libraries"models": ["app/""").replace("ADDED", added.toString())
            .replace("SHIPPED", shipped.toString())
    val wiring = Wiring(listOf(WiringReader().build("", parseObject(model)!!)), emptyList(), { NO_SCRIPT }) { Instant.EPOCH }
    val external: Path = file("external/external.jar", COMPILED)
    var preferred = emptyList<String>()
    val models = ModuleModels(Duration.ZERO, Duration.ZERO, Runnable::run, { preferred }) { wiring }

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
     * the variant [of], which compiles against [roots].
     */
    fun model(
        name: String,
        variant: String,
        module: String = "app",
        of: String = "debug",
        roots: String = ":@@:lib::debug,:@@:plain::debug,external"
    ) {
        val model = root.resolve("$module/build/model/$name").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="LIBRARY" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve("$of-artifact-dependencies.xml").writeText("""<dependencies><compile roots="$roots"/></dependencies>""")
        model.resolve("$of-artifact-libraries.xml").writeText(
            """<libraries>
              <library name=":@@:lib::debug" project=":lib"/>
              <library name=":@@:plain::debug" project=":plain"/>
              <library name="external" jars="$external"/>
              <library name="unused" jars="${root.resolve("external/unused.jar")}"/>
              <library name="ships checks" folder="${root.resolve("external/ships")}" lintJar="lint.jar" externalAnnotations="annotations.zip"/>
              <library name="ships none" folder="${root.resolve("external/plain")}" lintJar="lint.jar"/>
              <library name="annotated" folder="${root.resolve("external/annotated")}" externalAnnotations="annotations.zip"/>
              <library name="bare" folder="${root.resolve("external/bare")}" externalAnnotations="annotations.zip"/>
            </libraries>"""
        )
        model.resolve("$of.xml").writeText("""<variant package="app" minSdkVersion="26" targetSdkVersion="36">$variant</variant>""")
    }

    fun file(relPath: String, modified: Long): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText("")
            Files.setLastModifiedTime(it, FileTime.fromMillis(modified))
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
            ).inOrder()
        assertThat(checkout.find().friends.map { checkout.root.relativize(it).toString() }).containsExactly("app/build/classes")
    }

    @Test
    fun `the libraries a sync found for a build script newer than the model come first on the classpath`() {
        val checkout = Checkout(""""libraries": {"main": ["project::plain", "project::extra", "ADDED", "/gone/missing.jar"], "test": []}, """)

        assertThat(checkout.entries().take(2)).containsExactly("extra/build/libs/extra.jar", "external/added.jar").inOrder()
        assertThat(checkout.entries()).containsAtLeast("external/external.jar", "app/build/classes")
        assertThat(checkout.entries().none { it.endsWith("missing.jar") }).isTrue()
    }

    @Test
    fun `the lint checks libraries ship are those the lint model names that exist and those a sync found since`() {
        val modeled = Checkout()
        modeled.file("external/ships/lint.jar", COMPILED)
        val synced = Checkout(""""libraries": {"main": ["lint:SHIPPED", "lint:/gone/lint.jar"], "test": []}, """)
        synced.file("external/ships/lint.jar", COMPILED)

        assertThat(modeled.find().checks.map { modeled.root.relativize(it).toString() }).containsExactly("external/ships/lint.jar")
        assertThat(synced.find().checks.map { synced.root.relativize(it).toString() })
            .containsExactly("external/ships/lint.jar", "external/later/lint.jar").inOrder()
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
    fun `a variant's classpath is that of a lint model the build wrote for the variant, and there is none without such a model`() {
        val checkout = Checkout()
        val main = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin:src/release/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>"""

        fun of(sources: String): ModuleClasspath? =
            checkout.models.of(checkout.worktree, "app", sources, "Release")
        val unwritten = of("src/main")
        checkout.model("release", main, of = "release", roots = ":@@:lib::debug,external")
        val written = of("src/main")!!

        assertThat(unwritten).isNull()
        assertThat(checkout.models.of(checkout.worktree, "app", "src/main", "Staging")).isNull()
        assertThat(written.variant).isEqualTo("release")
        assertThat(written.origin).isEqualTo(checkout.root.resolve("app/build/model/release"))
        assertThat(written.written).isEqualTo(written.origin.resolve("module.xml").toFile().lastModified())
        assertThat((checkout.find().entries - written.entries.toSet()).map { checkout.root.relativize(it).toString() })
            .containsExactly("plain/build/libs/plain.jar")
        assertThat(of("src/debug")).isNull()
        assertThat(checkout.find().variant).isEqualTo("debug")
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
            ).inOrder()
    }

    @Test
    fun `main sources are given the module's resource directories and those its build generates into, and test sources none`() {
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

        assertThat(resources).containsExactly("app/src/main/res", "app/src/debug/res", "app/build/generated/res").inOrder()
        assertThat(checkout.find("src/test")!!.facts.resources).isEmpty()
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
}
