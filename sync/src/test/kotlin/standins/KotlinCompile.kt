package org.jetbrains.kotlin.gradle.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Nested

/** Stands in for what the Kotlin plugin's JVM compile tasks have in common. */
interface KotlinJvmCompile : Task

/** Stands in for the Kotlin plugin's compile task: what a sync reads of it, under the names the plugin gives them. */
abstract class KotlinCompile :
    DefaultTask(),
    KotlinJvmCompile {
    @get:Nested
    abstract val compilerOptions: CompilerOptions
    abstract val pluginClasspath: ConfigurableFileCollection
    abstract val pluginOptions: ListProperty<CompilerPluginConfig>
}

interface CompilerOptions {
    val jvmTarget: Property<JvmTarget>
}

enum class JvmTarget(
    val target: String
) {
    JVM_17("17")
}

/** Stands in for the options one compilation gives its compiler plugins, by plugin id. */
class CompilerPluginConfig(
    private val options: Map<String, List<SubpluginOption>>
) {
    fun allOptions(): Map<String, List<SubpluginOption>> =
        options
}

class SubpluginOption(
    val key: String,
    val value: String
)
