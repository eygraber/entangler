package com.toasttab.entangler.bridge.ktlint

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val LONG_LINE = "val text = \"${"a".repeat(60)}\"\n"

/** ktlint's own code style wants a blank line before the function. The `intellij_idea` style does not. */
private const val CROWDED = "class Crowded {\n    val one = 1\n    fun two() = 2\n}\n"

private const val BLANK_LINE_RULE = "standard:blank-line-before-declaration"
private const val LINE_LENGTH_RULE = "standard:max-line-length"

private val directory: Path = Files.createTempDirectory("ktlint-bridge")

private fun ask(content: String, overrides: Map<String, String?>, editorConfig: String? = null, format: Boolean = false): Map<String, Any?> {
    val settings = directory.resolve("settings-${System.nanoTime()}")
    Files.createDirectories(settings)
    val file = settings.resolve(".editorconfig")
    editorConfig?.let { file.writeText(it) }
    return KtlintBridge().apply(
        mapOf(
            "content" to content,
            "path" to settings.resolve("Crowded.kt").toString(),
            "editorConfig" to file.toString(),
            "overrides" to overrides,
            "settings" to settings.toString(),
            "format" to format,
        )
    )
}

private fun rules(content: String, overrides: Map<String, String?>, editorConfig: String? = null): List<String> =
    (ask(content, overrides, editorConfig)["errors"] as List<*>).map { (it as List<*>)[2] as String }

class KtlintBridgeTest {
    @Test
    fun `without overrides ktlint's own code style applies`() {
        assertEquals(listOf(BLANK_LINE_RULE), rules(CROWDED, emptyMap()))
        assertEquals(emptyList(), rules(LONG_LINE, emptyMap()))
    }

    @Test
    fun `a property the build overrides applies`() {
        assertEquals(listOf(LINE_LENGTH_RULE), rules(LONG_LINE, mapOf("max_line_length" to "40")))
    }

    @Test
    fun `an override named for a rule decides whether the rule runs`() {
        assertEquals(emptyList(), rules(LONG_LINE, mapOf("max_line_length" to "40", "ktlint_standard_max-line-length" to "disabled")))
    }

    @Test
    fun `with any override the code style is intellij_idea unless something sets it`() {
        val anything = mapOf("max_line_length" to "100")

        assertEquals(emptyList(), rules(CROWDED, anything))
        assertEquals(listOf(BLANK_LINE_RULE), rules(CROWDED, anything + ("ktlint_code_style" to "ktlint_official")))
        assertEquals(
            listOf(BLANK_LINE_RULE),
            rules(CROWDED, anything, editorConfig = "root = true\n\n[*.kt]\nktlint_code_style = ktlint_official\n")
        )
    }

    @Test
    fun `an error formatting cannot correct is reported once, where formatting leaves it`() {
        val content = "class Crowded {\n    val one = 1\n    fun two() = 2\n    $LONG_LINE}\n"

        val reply = ask(content, mapOf("max_line_length" to "40", "ktlint_code_style" to "ktlint_official"), format = true)
        val formatted = (reply["formatted"] as String).lines()
        val errors = (reply["errors"] as List<*>).map { it as List<*> }

        assertEquals(listOf(LINE_LENGTH_RULE), errors.map { it[2] })
        assertEquals(LONG_LINE.trim(), formatted[(errors.single()[0] as String).toInt() - 1].trim())
        assertTrue(formatted.size > content.lines().size, formatted.joinToString("\n"))
    }

    @Test
    fun `an override ktlint has no property for is dropped`() {
        assertEquals(
            listOf(BLANK_LINE_RULE),
            rules(CROWDED, mapOf("not_a_property" to "1"), editorConfig = "root = true\n\n[*.kt]\nktlint_code_style = ktlint_official\n")
        )
        assertTrue(rules(LONG_LINE, mapOf("not_a_property" to "1", "max_line_length" to "40")).contains(LINE_LENGTH_RULE))
    }
}
