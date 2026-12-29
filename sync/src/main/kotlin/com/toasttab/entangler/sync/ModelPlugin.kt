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

import org.gradle.api.DefaultTask
import org.gradle.api.IsolatedAction
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.invocation.Gradle
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.io.File

/** The task every project gets. */
internal const val TASK = "entanglerModel"

/**
 * Applied by an init script to the build a worker syncs. Registers [TASK] in every project, which writes how the project's build
 * wires its static analysis into the directory named by `-Dentangler.out`. Paths inside the checkout named by `-Dentangler.root`
 * are relative to it. `-Dentangler.stamp` names the version of this plugin.
 */
class ModelPlugin : Plugin<Gradle> {
    override fun apply(gradle: Gradle) {
        gradle.lifecycle.beforeProject(Register())
    }
}

/** Gives a project its [TASK]. It holds nothing, so Gradle can hand a copy of it to each project. */
internal class Register : IsolatedAction<Project> {
    override fun execute(project: Project) {
        // Read so that a build configured by another version of this plugin is configured again, not taken from Gradle's cache.
        project.providers.systemProperty("entangler.stamp").orNull
        project.tasks.register(TASK, ModelTask::class.java) { task ->
            val root = project.providers.systemProperty("entangler.root").get()
            val read = lazy { ProjectReader(project, root).read() }
            task.model.set(project.provider { read.value.project })
            task.shared.set(
                project.provider { read.value.shared.flatMap { (section, held) -> held.map { (id, json) -> "$section/$id" to json } }.toMap() }
            )
            task.target.set(File(project.providers.systemProperty("entangler.out").get(), "${project.path.replace(':', '%')}.json"))
        }
    }
}

/** Writes what a project reported, and what its sections share that no project has written yet. */
abstract class ModelTask : DefaultTask() {
    /** The project's part of the model, as JSON. */
    @get:Input
    abstract val model: Property<String>

    /** What the project's sections share with other projects', as JSON, by `<section>/<id>`. */
    @get:Input
    abstract val shared: MapProperty<String, String>

    /** Where the project's part of the model goes. What is shared goes into `shared/<section>` beside it. */
    @get:OutputFile
    abstract val target: RegularFileProperty

    /** Writes [model] to [target], and beside it each of [shared] that is not there yet. */
    @TaskAction
    fun write() {
        val file = target.get().asFile
        val directory = File(file.parentFile, "shared")
        shared.get().forEach { (id, json) ->
            val written = File(directory, "$id.json")
            if (!written.exists()) {
                written.parentFile.mkdirs()
                written.writeText(json)
            }
        }
        file.writeText(model.get())
    }
}
