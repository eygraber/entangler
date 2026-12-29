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

@file:Suppress("InvalidPackageDeclaration", "UnusedPrivateProperty", "AbstractClassCanBeConcreteClass", "SerialVersionUIDInSerializableClass")

package com.toasttab.entangler.analyzer.spotless.sync

import org.gradle.api.DefaultTask
import java.io.File
import java.io.Serializable
import java.nio.charset.Charset

/** Stands in for the Spotless extension, which keeps its formats in a field. */
internal class SpotlessExtension(
    private val formats: Map<String, FormatExtension>
) {
    val lineEndings = "UNIX"
    val encoding: Charset = Charsets.UTF_8
}

/** Stands in for one Spotless format, which keeps what it covers and how it leaves a file in fields. */
internal class FormatExtension(
    private val target: Any?,
    private val targetExclude: Any?,
    private val lineEndings: String?,
    private val encoding: Charset?
)

/** Stands in for a format's task. */
internal abstract class SpotlessTask : DefaultTask() {
    var stepsInternalRoundtrip = Roundtrip(emptyList())
}

internal class Roundtrip(
    val steps: List<Any>
)

/** Stands in for a step: it names files as files and as paths, as steps do. */
class Step(
    val name: String,
    private val files: List<File>,
    private val paths: List<String>
) : Serializable
