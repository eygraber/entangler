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

/** The elements directly inside this one that are named [name]. */
internal fun Element.children(name: String): List<Element> =
    generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().filter { it.tagName == name }.toList()

/** The elements anywhere inside this one that are named [name], in document order. */
internal fun Element.descendants(name: String): List<Element> {
    val nodes = getElementsByTagName(name)
    return (0 until nodes.length).map { nodes.item(it) as Element }
}
