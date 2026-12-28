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

package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import org.gradle.api.DefaultTask
import org.gradle.api.tasks.Copy
import org.junit.jupiter.api.Test

/** A task of the build's own, which a sync may create to see what it depends on. */
internal abstract class OwnTask : DefaultTask()

class TaskGraphTest {
    private val checkout = Checkout()
    private val project = checkout.project
    private val tasks = project.tasks

    init {
        tasks.register("detekt", OwnTask::class.java)
        tasks.register("spotlessCheck", OwnTask::class.java)
    }

    private fun graph(): TaskGraph {
        val reader = checkout.reader()
        reader.analysis["detekt"] = "detekt"
        reader.analysis["spotlessCheck"] = "spotless"
        return TaskGraph(reader)
    }

    @Test
    fun `a task that only runs analyzers is told apart from one that also does work or depends on something else`() {
        tasks.register("analyze", OwnTask::class.java) { it.dependsOn("spotlessCheck", "detekt") }
        tasks.register("verify", OwnTask::class.java) { it.dependsOn("analyze") }
        tasks.register("release", OwnTask::class.java) { it.dependsOn("analyze").doLast { } }
        tasks.register("assemble", OwnTask::class.java)
        tasks.register("build", OwnTask::class.java) { it.dependsOn("verify", "assemble") }
        tasks.register("idle", OwnTask::class.java) { it.dependsOn("assemble") }

        val graph = graph()

        assertThat(graph.tasks).containsExactly(
            "detekt",
            listOf("detekt"),
            "spotlessCheck",
            listOf("spotless"),
            "analyze",
            listOf("detekt", "spotless"),
            "verify",
            listOf("detekt", "spotless")
        )
        assertThat(graph.umbrellas).containsExactly("release", "build")
    }

    @Test
    fun `a dependency is read however the build names the task`() {
        val detekt = tasks.named("detekt")
        tasks.register("byProvider", OwnTask::class.java) { it.dependsOn(detekt) }
        tasks.register("byTask", OwnTask::class.java) { it.dependsOn(detekt.get()) }
        tasks.register("byPath", OwnTask::class.java) { it.dependsOn(":detekt") }
        tasks.register("byCollection", OwnTask::class.java) { it.dependsOn(tasks.matching { task -> task.name == "detekt" }) }
        tasks.register("byList", OwnTask::class.java) { it.dependsOn(listOf("detekt", project.provider { "spotlessCheck" })) }

        val graph = graph()

        assertThat(graph.tasks.keys).containsAtLeast("byProvider", "byTask", "byPath", "byCollection", "byList")
        assertThat(graph.tasks["byList"]).containsExactly("detekt", "spotless").inOrder()
        assertThat(graph.umbrellas).isEmpty()
    }

    @Test
    fun `a task that depends on another project's task, on something that names no task or on what is not known yet runs more than analyzers`() {
        tasks.register("across", OwnTask::class.java) { it.dependsOn("detekt", ":other:compile") }
        tasks.register("unnamed", OwnTask::class.java) { it.dependsOn("detekt", 42) }
        tasks.register("unknown", OwnTask::class.java) { it.dependsOn("detekt", project.provider<String> { error("not known yet") }) }

        val graph = graph()

        assertThat(graph.umbrellas).containsExactly("across", "unnamed", "unknown")
        assertThat(graph.tasks.keys).containsExactly("detekt", "spotlessCheck")
    }

    @Test
    fun `tasks that depend on each other are followed once`() {
        tasks.register("one", OwnTask::class.java) { it.dependsOn("two", "detekt") }
        tasks.register("two", OwnTask::class.java) { it.dependsOn("one") }

        val graph = graph()

        assertThat(graph.umbrellas).containsExactly("one", "two")
    }

    @Test
    fun `a task reached by two ways still runs only analyzers`() {
        tasks.register("shared", OwnTask::class.java) { it.dependsOn("detekt") }
        tasks.register("left", OwnTask::class.java) { it.dependsOn("shared") }
        tasks.register("right", OwnTask::class.java) { it.dependsOn("shared") }
        tasks.register("all", OwnTask::class.java) { it.dependsOn("left", "right") }

        val graph = graph()

        assertThat(graph.tasks.keys).containsAtLeast("shared", "left", "right", "all")
        assertThat(graph.umbrellas).isEmpty()
    }

    @Test
    fun `a task of a plugin that does the build's work is not created, and neither is the sync's own`() {
        var created = false
        tasks.register("copy", Copy::class.java) {
            created = true
            it.dependsOn("detekt")
        }
        tasks.register(TASK, OwnTask::class.java) {
            created = true
            it.dependsOn("detekt")
        }

        val graph = graph()

        assertThat(created).isFalse()
        assertThat(graph.tasks.keys).containsExactly("detekt", "spotlessCheck")
        assertThat(graph.umbrellas).isEmpty()
    }

    @Test
    fun `a task that cannot be created is left out`() {
        tasks.register("broken", OwnTask::class.java) { error("cannot be configured") }

        assertThat(graph().umbrellas).isEmpty()
    }

    @Test
    fun `what check runs is followed through the tasks between`() {
        tasks.register("analyze", OwnTask::class.java) { it.dependsOn("detekt") }
        tasks.register("check", OwnTask::class.java) { it.dependsOn("analyze") }

        assertThat(graph().checked).containsExactly("check", "analyze", "detekt")
    }
}
