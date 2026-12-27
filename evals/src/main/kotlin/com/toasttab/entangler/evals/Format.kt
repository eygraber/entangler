package com.toasttab.entangler.evals

import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.medianOrNull

/** [value] rounded to [places] digits after the point, as [fixed] rounds. */
internal fun rounded(value: Double, places: Int): Double =
    value.fixed(places).toDouble()

/** [value] as dollars and cents, or `no rate` when there is none. */
internal fun dollars(value: Double?): String =
    if (value == null) "no rate" else "$" + value.fixed(2)

/** The middle of [values], which must not be empty: the mean of the two middle ones when their number is even. */
internal fun median(values: List<Double>): Double =
    values.medianOrNull() ?: error("no median of no values")
