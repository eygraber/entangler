package com.toasttab.entangler

import org.w3c.dom.Element
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The root element of the XML document at [file]. A document that declares a document type is refused, so none can have the
 * parser read anything but the document itself.
 */
internal fun parseXml(file: Path): Element {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    return factory.newDocumentBuilder().parse(file.toFile()).documentElement
}
