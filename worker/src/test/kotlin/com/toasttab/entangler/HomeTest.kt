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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.writeText

private val NAMED =
    mapOf(
        "ENTANGLER_PORT" to "47916",
        "ENTANGLER_LOGS" to "/state/logs",
        "ENTANGLER_CACHE" to "/state/cache",
        "ENTANGLER_RUNTIME" to "/run/entangler",
        "ENTANGLER_CONFIG" to "/state/config",
    )

class HomeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a worker keeps each kind of file in the directory the launcher named for it, and nothing in the installation`() {
        val home = homeOf(root, NAMED)!!

        assertThat(home.port).isEqualTo(47916)
        assertThat(
            listOf(home.logs, home.cache, home.run).map {
                it.toString()
            }
        )
            .containsExactly("/state/logs", "/state/cache", "/run/entangler")
            .inOrder()
        assertThat(
            listOf(home.socket, home.lock).map {
                it.toString()
            }
        )
            .containsExactly("/run/entangler/worker.sock", "/run/entangler/worker.lock")
        assertThat(listOf(home.sync, home.scratch, home.update).map { it.toString() })
            .containsExactly("/state/cache/sync", "/state/cache/tmp", "/state/cache/update.json")
            .inOrder()
        assertThat(home.mode.toString()).isEqualTo("/state/config/mode")
        assertThat(home.launcher).isEqualTo(root.resolve("bin/entangle"))
    }

    @Test
    fun `a worker the launcher did not start is told no port or directory, and has no home`() {
        assertThat(NAMED.keys.map { homeOf(root, NAMED - it) }.distinct()).containsExactly(null)
        assertThat(homeOf(root, NAMED + ("ENTANGLER_PORT" to "http"))).isNull()
        assertThat(homeOf(root, NAMED + ("ENTANGLER_LOGS" to ""))).isNull()
    }

    @Test
    fun `a source checkout runs the sync and the tool halves it built, and a distribution those beside the launcher's directory`() {
        val checkout = homeOf(root.resolve("checkout"), NAMED)!!
        val unpacked = root.resolve("unpacked")
        unpacked.resolve("lib").createDirectories().resolve("worker.jar").writeText("")
        val distribution = homeOf(unpacked, NAMED)!!

        assertThat(checkout.source).isTrue()
        assertThat(checkout.tools).isEqualTo(root.resolve("checkout/build/install/worker/tools"))
        assertThat(checkout.syncScript).isEqualTo(root.resolve("checkout/build/install/worker/sync/model.init.gradle"))
        assertThat(checkout.syncLogic).isEqualTo(root.resolve("checkout/build/install/worker/sync"))
        assertThat(distribution.source).isFalse()
        assertThat(distribution.tools).isEqualTo(unpacked.resolve("tools"))
        assertThat(distribution.syncScript).isEqualTo(unpacked.resolve("sync/model.init.gradle"))
        assertThat(distribution.syncLogic).isEqualTo(unpacked.resolve("sync"))
    }

    @Test
    fun `the jars in the extensions directory when the home is made are loaded into a sync after the sync's own, and nothing else in it is`() {
        val before = homeOf(root.resolve("checkout"), NAMED)!!
        val sync = before.syncLogic.createDirectories()
        listOf("sync.jar", "analyzer-one-sync.jar", "model.init.gradle").forEach { sync.resolve(it).writeText("") }
        val extensions = root.resolve("checkout/extensions").createDirectories()
        listOf("b.jar", "a.jar", "C.JAR", "d.Jar", "README.md").forEach { extensions.resolve(it).writeText("") }
        extensions.resolve("tools").createDirectories().resolve("half.jar").writeText("")
        val checkout = homeOf(root.resolve("checkout"), NAMED)!!

        assertThat(before.extensionJars).isEmpty()
        assertThat(before.syncJars()).containsExactly(sync.resolve("analyzer-one-sync.jar"), sync.resolve("sync.jar")).inOrder()
        assertThat(checkout.extensions).isEqualTo(extensions)
        assertThat(checkout.extensionJars.map { it.name }).containsExactly("C.JAR", "a.jar", "b.jar").inOrder()
        assertThat(checkout.syncJars().map { it.name }).containsExactly("analyzer-one-sync.jar", "sync.jar", "C.JAR", "a.jar", "b.jar").inOrder()
    }
}
