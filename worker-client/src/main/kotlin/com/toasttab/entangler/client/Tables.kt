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
