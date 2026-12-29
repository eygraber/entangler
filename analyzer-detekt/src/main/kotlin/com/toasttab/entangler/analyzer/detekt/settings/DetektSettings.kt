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

package com.toasttab.entangler.analyzer.detekt.settings

/**
 * What detekt is told for one file besides the file. The request's environment names the configuration, rule jars and classpath.
 *
 * @property full whether to run with type resolution
 * @property errorsOnly whether to stop at the file's syntax and compiler errors and run no rules, which only a request with
 * type resolution can ask
 * @property beside other files of the module as they are now, which the file resolves against ahead of the classpath
 * @property configs the configuration files, in the order detekt reads them
 * @property buildUponDefaultConfig whether the configuration adds to detekt's own
 * @property plugins the rule jars
 * @property pluginsName names the contents of the rule jars
 * @property classpath what the file's source set compiles against
 * @property friends the entries of [classpath] whose internal declarations the file may use
 * @property jvmTarget null for detekt's own
 * @property compiler what else the file's source set is compiled with, which only a request with type resolution reads
 * @property baseline the baseline to leave out what it lists, or null for none
 */
class DetektSettings(
    val full: Boolean,
    val errorsOnly: Boolean,
    val beside: List<DetektSource>,
    val configs: List<String>,
    val buildUponDefaultConfig: Boolean,
    val plugins: List<String>,
    val pluginsName: String,
    val classpath: List<String>,
    val friends: List<String>,
    val jvmTarget: String?,
    val compiler: DetektCompiler,
    val baseline: String?,
)

/**
 * What the Kotlin compile task of a source set gives the compiler, beside the classpath and the JVM target.
 *
 * @property languageVersion null for the compiler's own, as is [apiVersion]
 * @property arguments the compiler arguments, opt-ins and explicit API mode among them
 * @property plugins the jars of the compiler plugins
 * @property pluginOptions each as `plugin:<plugin id>:<key>=<value>`
 * @property pluginsWhole whether every jar of the plugins is there, without which none is loaded
 */
class DetektCompiler(
    val languageVersion: String?,
    val apiVersion: String?,
    val arguments: List<String>,
    val plugins: List<String>,
    val pluginOptions: List<String>,
    val pluginsWhole: Boolean,
) {
    companion object {
        /** The compiler as it is without a compile task's settings. */
        val PLAIN = DetektCompiler(null, null, emptyList(), emptyList(), emptyList(), true)
    }
}

/** A file's [content] at [relPath] under the checkout. */
class DetektSource(
    val relPath: String,
    val content: String
)
