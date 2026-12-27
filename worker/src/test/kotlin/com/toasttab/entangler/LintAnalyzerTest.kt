package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.configurations
import com.toasttab.entangler.engine.declaredInSources
import com.toasttab.entangler.engine.resourcesBeside
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val RESOURCES = "app/src/main/res"
private const val MISSING = "Class referenced in the layout file, `%s`, was not found in the project or the libraries"

private fun resources(root: Path, vararg files: String) {
    files.forEach { root.resolve("$RESOURCES/$it").apply { parent.createDirectories() }.writeText("<merge/>\n") }
}

class LintAnalyzerTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a resource file is given with the other XML resources of its source set and of the main one`() {
        resources(root, "layout/screen.xml", "layout-land/screen.xml", "values/ids.xml", "menu/actions.xml", "drawable/icon.png")
        resources(root, "../../debug/res/layout/probe.xml", "../../debug/res/values/ids.xml", "../../release/res/values/ids.xml")
        val debug = "app/src/debug/res"

        assertThat(resourcesBeside(root, "$RESOURCES/layout/screen.xml"))
            .containsExactly("$RESOURCES/layout-land/screen.xml", "$RESOURCES/menu/actions.xml", "$RESOURCES/values/ids.xml")
            .inOrder()
        assertThat(resourcesBeside(root, "$debug/layout/probe.xml")).containsExactly(
            "$debug/values/ids.xml",
            "$RESOURCES/layout-land/screen.xml",
            "$RESOURCES/layout/screen.xml",
            "$RESOURCES/menu/actions.xml",
            "$RESOURCES/values/ids.xml",
        )
        assertThat(resourcesBeside(root, "absent/src/main/res/layout/screen.xml")).isEmpty()
    }

    @Test
    fun `a layout is compared with the files of its name in the other directories of its resource type`() {
        resources(root, "layout/screen.xml", "layout-land/screen.xml", "layout-sw600dp-land/screen.xml", "layout-land/other.xml")
        resources(root, "layouts/screen.xml", "menu/screen.xml", "drawable/screen.xml")

        assertThat(configurations(root, "$RESOURCES/layout/screen.xml", Files::exists))
            .containsExactly("$RESOURCES/layout-land/screen.xml", "$RESOURCES/layout-sw600dp-land/screen.xml")
            .inOrder()
        assertThat(configurations(root, "$RESOURCES/layout-land/screen.xml", Files::exists))
            .containsExactly("$RESOURCES/layout-sw600dp-land/screen.xml", "$RESOURCES/layout/screen.xml")
            .inOrder()
    }

    @Test
    fun `a values file is compared with its translations, and a file alone in its type with nothing`() {
        resources(root, "values/strings.xml", "values-fr/strings.xml", "values-fr/plurals.xml", "drawable-v24/shape.xml")

        assertThat(configurations(root, "$RESOURCES/values/strings.xml", Files::exists)).containsExactly("$RESOURCES/values-fr/strings.xml")
        assertThat(configurations(root, "$RESOURCES/drawable-v24/shape.xml", Files::exists)).isEmpty()
        assertThat(configurations(root, "$RESOURCES/menu/actions.xml", Files::exists)).isEmpty()
    }

    @Test
    fun `a file that has gone since its directory was listed is not compared with`() {
        resources(root, "layout/screen.xml", "layout-land/screen.xml")

        assertThat(configurations(root, "$RESOURCES/layout/screen.xml") { false }).isEmpty()
    }

    @Test
    fun `a class said to be missing is declared when a source file of the module is named after it`() {
        val module = root.resolve("app")
        listOf("src/main/kotlin/com/example/Dial.kt", "src/debug/java/com/example/Probe.java").forEach {
            module.resolve(it).apply { parent.createDirectories() }.writeText("")
        }

        assertThat(declaredInSources(module, MISSING.format("com.example.Dial"), Files::exists)).isTrue()
        assertThat(declaredInSources(module, MISSING.format("com.example.Dial\$Hand"), Files::exists)).isTrue()
        assertThat(declaredInSources(module, MISSING.format("com.example.Probe.Tip"), Files::exists)).isTrue()
        assertThat(declaredInSources(module, MISSING.format("com.example.Dail"), Files::exists)).isFalse()
        assertThat(declaredInSources(module, MISSING.format("com.other.Dial"), Files::exists)).isFalse()
        assertThat(declaredInSources(module, "names no class", Files::exists)).isFalse()
        assertThat(declaredInSources(root.resolve("absent"), MISSING.format("com.example.Dial"), Files::exists)).isFalse()
    }
}
