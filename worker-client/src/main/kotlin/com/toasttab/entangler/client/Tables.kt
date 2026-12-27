package com.toasttab.entangler.client

/** A line of a Markdown table with [cells]. */
fun tableRow(cells: List<Any>): String =
    "| " + cells.joinToString(" | ") + " |"

/** The lines of a Markdown table: the cells of [header], the rule under them, and the cells of each of [rows]. */
fun tableLines(header: List<Any>, rows: List<List<Any>>): List<String> =
    listOf(tableRow(header), "|" + "---|".repeat(header.size)) + rows.map { tableRow(it) }

/** A Markdown table with the cells of [header] over those of each of [rows], followed by an empty line. */
fun table(header: List<Any>, rows: List<List<Any>>): String =
    tableLines(header, rows).joinToString("") { "$it\n" } + "\n"
