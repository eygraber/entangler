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

package com.toasttab.entangler.analyzer.api

import java.nio.file.Path
import java.util.Arrays

/**
 * Where the entries of a baseline file are.
 *
 * @property head what a slice starts with
 * @property tail what a slice ends with
 * @property spans for each key, where each entry listed under it starts and ends in the file, in bytes
 */
class BaselineIndex(
    val head: ByteArray,
    val tail: ByteArray,
    val spans: Map<String, List<LongRange>>
)

/**
 * Cuts a per-file baseline out of a repo-wide one, so the analyzer still does its own baseline matching without parsing megabytes
 * of XML on every run. Entries are copied byte for byte.
 */
interface Baselines {
    /**
     * The subset of [baseline] whose entries are listed under [key], as a file of its own. [index] reads where the entries
     * are, once for each state of the file.
     */
    fun slice(baseline: Path, key: String, index: (ByteArray) -> BaselineIndex): Path
}

/**
 * Where each entry of a baseline is, by the keys it is listed under. An entry runs from where [open] finds one at or after a
 * position to the end of the next [close], and [keys] reads its keys between the two.
 */
fun baselineSpans(bytes: ByteArray, open: (Int) -> Int, close: ByteArray, keys: (Int, Int) -> Collection<String>): Map<String, List<LongRange>> {
    val spans = mutableMapOf<String, MutableList<LongRange>>()
    var at = open(0)
    while (at >= 0) {
        val end = bytes.find(close, at)
        if (end < 0) {
            break
        }
        val span = at.toLong()..<end + close.size.toLong()
        keys(at, end).forEach { spans.getOrPut(it) { mutableListOf() } += span }
        at = open(end)
    }
    return spans
}

/** Where [marker] first starts at or after [from], or -1. */
fun ByteArray.find(marker: ByteArray, from: Int): Int {
    val first = marker[0]
    val last = size - marker.size
    var at = from
    while (at <= last) {
        if (this[at] == first && Arrays.equals(this, at, at + marker.size, marker, 0, marker.size)) {
            return at
        }
        at++
    }
    return -1
}
