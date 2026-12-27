package com.toasttab.entangler.evals

import java.math.BigDecimal
import java.math.RoundingMode

/** [value] with [places] digits after the point, the nearest such number and the even one of two equally near. */
internal fun fixed(value: Double, places: Int): String {
    val text = BigDecimal(value).setScale(places, RoundingMode.HALF_EVEN).toPlainString()
    return if (value < 0 && !text.startsWith("-")) "-$text" else text
}

/** [value] rounded to [places] digits after the point, as [fixed] rounds. */
internal fun rounded(value: Double, places: Int): Double =
    fixed(value, places).toDouble()

/** [value] as dollars and cents, or `no rate` when there is none. */
internal fun dollars(value: Double?): String =
    if (value == null) "no rate" else "$" + fixed(value, 2)

/** The middle of [values], which must not be empty: the mean of the two middle ones when their number is even. */
internal fun median(values: List<Double>): Double {
    check(values.isNotEmpty()) { "no median of no values" }
    val sorted = values.sorted()
    val half = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[half] else (sorted[half - 1] + sorted[half]) / 2
}

/** A Markdown table with the cells of [header] over those of each of [lines], followed by an empty line. */
internal fun table(header: List<String>, lines: List<List<Any>>): String =
    (listOf(row(header), "|" + "---|".repeat(header.size)) + lines.map { row(it) }).joinToString("") { "$it\n" } + "\n"

private fun row(cells: List<Any>): String =
    "| " + cells.joinToString(" | ") + " |"
