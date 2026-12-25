package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.ProjectWiring
import com.toasttab.entangler.workspace.SpotlessFormat
import org.junit.jupiter.api.Test
import java.util.Base64

private val synced: ProjectWiring by lazy { formatted.build.rootProject() }

private fun format(name: String): SpotlessFormat =
    synced.spotless!!.formats.single { it.name == name }

class SyncScriptTest {
    @Test
    fun `Spotless is reported with each format's steps, what it reads and how it leaves a file`() {
        val spotless = synced.spotless!!

        assertThat(spotless.formats.map { it.name }).containsExactly("kotlin", "notes").inOrder()
        assertThat(spotless.formats.map { format -> format.steps.map { it.name } })
            .containsExactly(listOf("ktlint"), listOf("trimTrailingWhitespace", "endWithNewline"))
            .inOrder()
        assertThat(spotless.formats.map { it.ending to it.encoding }.distinct()).containsExactly("GIT_ATTRIBUTES_FAST_ALLSAME" to "UTF-8")
        assertThat(spotless.formats.map { it.unable }).containsExactly(null, null).inOrder()
        assertThat(format("kotlin").covers("src/main/kotlin/A.kt")).isTrue()
        assertThat(format("kotlin").covers("other/src/main/kotlin/B.kt")).isFalse()
        assertThat(format("notes").covers("notes/a.txt")).isTrue()
        assertThat(spotless.lib.filter { it.substringAfterLast('/').startsWith("spotless-lib-") }).isNotEmpty()
    }

    @Test
    fun `a format is read after Spotless has set it up, which it does only once its task is asked for`() {
        val lists = formatted.build.otherProject().spotless!!.formats.single()

        assertThat(lists.steps.map { it.name }).containsExactly("endWithNewline")
        assertThat(lists.covers("other/names.list")).isTrue()
        assertThat(lists.covers("names.list")).isFalse()
    }

    @Test
    fun `a step is written with the files it names, those of the checkout relative to it`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)
        val written = String(Base64.getDecoder().decode(state.str("bytes")), Charsets.ISO_8859_1)

        assertThat(state.strings("local")).containsExactly(".editorconfig", "built/com/example/rules/1.0/rules-1.0.jar").inOrder()
        assertThat(state.strings("fetched").filterNot { it.startsWith("$ktlintRepository/") }).isEmpty()
        assertThat(state.strings("fetched").map { it.substringAfterLast('/') }).contains("ktlint-cli-$KTLINT.jar")
        assertThat(written).doesNotContain(formatted.build.root.toString())
        assertThat(written).contains("/@entangler-checkout@/.editorconfig")
    }

    @Test
    fun `a jar the build adds to configurations named for Spotless is no file of a step, because Spotless resolves through none`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)

        assertThat((state.strings("local") + state.strings("fetched")).filter { "hooked" in it }).isEmpty()
    }

    @Test
    fun `a format whose steps Gradle cannot resolve is reported as unread, and fails a sync that did not try the network`() {
        val build = FormattedBuild("com.example:missing:1.0")

        build.sync().build()
        val unread = build.rootProject()
        val formats = unread.spotless!!.formats
        val offline = build.sync("--offline").buildAndFail()

        assertThat(formats.single { it.name == "kotlin" }.unable).isNotNull()
        assertThat(formats.single { it.name == "notes" }.unable).isNull()
        assertThat(unread.tasks["spotlessNotesCheck"]).containsExactly("spotless")
        assertThat(unread.tasks).doesNotContainKey("spotlessKotlinCheck")
        assertThat(unread.umbrellas).contains("spotlessCheck")
        assertThat(offline.output).contains("com.example:missing:1.0")
    }

    @Test
    fun `the detekt task that check runs is told apart from the ones the plugin registers for each source set`() {
        val detekt = synced.detekt!!

        assertThat(detekt.plain.map { it.name }).containsExactly("detekt")
        assertThat(detekt.typed.map { it.name }).isEmpty()
        assertThat(synced.tasks["detektMain"]).containsExactly("detekt-tr")
    }

    @Test
    fun `a task that only runs analyzers is told apart from one that does other work`() {
        assertThat(synced.tasks["detekt"]).containsExactly("detekt")
        assertThat(synced.tasks["spotlessCheck"]).containsExactly("spotless")
        assertThat(synced.tasks["analyze"]).containsExactly("detekt", "spotless")
        assertThat(synced.tasks).doesNotContainKey("check")
        assertThat(synced.umbrellas).containsAtLeast("check", "build", "everything")
    }
}
