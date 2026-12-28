/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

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
