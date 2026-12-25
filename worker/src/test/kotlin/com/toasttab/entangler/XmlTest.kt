package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.xml.sax.SAXParseException
import java.nio.file.Files
import kotlin.io.path.writeText

class XmlTest {
    private val directory = Files.createTempDirectory("xml")

    @Test
    fun `a document is read from its root element`() {
        val file = directory.resolve("module.xml").also { it.writeText("<module name=\"app\"><variant name=\"debug\"/></module>") }

        assertThat(parseXml(file).getAttribute("name")).isEqualTo("app")
    }

    @Test
    fun `a document that declares a document type is refused`() {
        val file = directory.resolve("module.xml")
        file.writeText("<!DOCTYPE module [<!ENTITY held \"kept\">]><module name=\"&held;\"/>")

        assertThrows<SAXParseException> { parseXml(file) }
    }
}
