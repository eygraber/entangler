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

package com.toasttab.entangler.analyzer.spotless.settings

/**
 * One Spotless format to apply to a file, besides the file. The request's path is the file's real path.
 *
 * @property ending the line ending the format leaves
 * @property steps the format's steps, in its order
 * @property configs each settings file a step may read for the file besides those the steps name, with a name for what it holds now
 */
class SpotlessSettings(
    val ending: String,
    val steps: List<Step>,
    val configs: Map<String, String>,
) {
    /**
     * @property name the step's name in the build
     * @property id names the step's state, the same for steps that are set up alike
     * @property bytes the step as the sync wrote it
     * @property local for each file of the checkout that the step names, relative to the checkout, the file to read in its place
     * @property file for a step that reads the file it is handed and not the content, a file that holds the content, or else null
     */
    class Step(
        val name: String,
        val id: String,
        val bytes: ByteArray,
        val local: Map<String, String>,
        val file: String?,
    )
}

/** The severity of what a step reports and cannot correct, placed in the rewritten file. */
const val UNCORRECTED = "uncorrected"

/** The severity of a finding that names a step that could not work on the content at all, and says why. */
const val FAILED = "failed"
