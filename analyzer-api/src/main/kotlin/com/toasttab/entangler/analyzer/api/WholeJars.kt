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

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * Copies under [directory] of jars a build makes, each named by what it holds. A tool that keeps a jar open is given the copy,
 * which never changes, so that it reads neither a jar its build is writing nor, through what it opened before, one the build
 * has made again.
 */
class WholeJars(
    private val files: FileFacts,
    private val directory: Path
) {
    private val known = ConcurrentHashMap<String, Path>()

    /** A copy of [jar] as it is now, or null when it cannot be read or is not a whole jar, as while its build is writing it. */
    fun of(jar: Path): Path? {
        val stamp = files.stamp(jar)
        known[stamp]?.takeIf { it.exists() }?.let { return it }
        val bytes =
            try {
                jar.readBytes()
            } catch (_: IOException) {
                return null
            }
        val copy = directory.resolve("${sha256(bytes)}.jar")
        if (!copy.exists() && !write(bytes, copy)) {
            return null
        }
        if (files.stamp(jar) == stamp) {
            known[stamp] = copy
        }
        return copy
    }

    private fun write(bytes: ByteArray, copy: Path): Boolean {
        directory.createDirectories()
        val written = Files.createTempFile(directory, "writing", ".jar")
        try {
            written.writeBytes(bytes)
            if (!whole(written)) {
                return false
            }
            Files.move(written, copy, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            written.deleteIfExists()
        }
    }

    /** Whether every entry the jar lists is there and holds what the list says of it. */
    private fun whole(jar: Path): Boolean =
        try {
            ZipFile(jar.toFile()).use { zip ->
                zip.entries().asSequence().all { entry ->
                    val sum = CRC32()
                    zip.getInputStream(entry).use { held -> sum.update(held.readBytes()) }
                    sum.value == entry.crc
                }
            }
        } catch (_: IOException) {
            false
        }
}
