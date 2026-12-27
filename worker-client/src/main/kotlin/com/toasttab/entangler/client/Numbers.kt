package com.toasttab.entangler.client

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The number with so many [digits] after the point: the nearest such number, and the even one of two equally near. A negative
 * number that rounds to zero keeps its sign, and one that is not finite prints as it is.
 */
fun Double.fixed(digits: Int): String {
    if (!isFinite()) {
        return toString()
    }
    val text = BigDecimal(this).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    return if (this < 0 && !text.startsWith("-")) "-$text" else text
}

/** The middle of the values, the mean of the middle two when their number is even, or null when there are none. */
fun List<Double>.medianOrNull(): Double? {
    val ordered = sorted()
    val middle = ordered.size / 2
    return when {
        ordered.isEmpty() -> null
        ordered.size % 2 == 1 -> ordered[middle]
        else -> (ordered[middle - 1] + ordered[middle]) / 2
    }
}
