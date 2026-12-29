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

package com.toasttab.entangler.analyzer.lint.settings

/**
 * What lint is told for one file besides the file, which writes its report where [args] say.
 *
 * @property args lint's command line
 * @property report where that command line has lint write its report
 * @property empty an existing empty directory
 * @property beside other Kotlin files of the module, which lint reads as source in place of their compiled classes
 * @property checkTestSources whether every check also runs on test sources, as the build's lint options say
 * @property everyResource whether the lint project lists every XML resource file its module's checks across resources read
 * @property manifestUnsure why the manifest the lint project lists may not be the one a build would merge for the module, or
 * null when it is that
 * @property sourceSet what kind of sources lint takes a Kotlin file for, by the name lint has for the kind
 * @property resources the directories lint looks the module's resources up in for a Kotlin file
 * @property resourcesStamp names what [resources] hold
 * @property partial the directory the lint project names for partial results, when lint analyzes the file with none of
 * [resources] and reports against them afterwards, as a build's lint task does for test sources and test fixtures, or null
 * when one run of lint does both
 * @property backported the files that list what the build desugars, when it desugars the core library
 * @property folders the test and test-fixture source directories lint's project answers with for a Kotlin file
 */
class LintSettings(
    val args: List<String>,
    val report: String,
    val empty: String,
    val beside: List<LintSource>,
    val checkTestSources: Boolean,
    val everyResource: Boolean,
    val manifestUnsure: String?,
    val sourceSet: String,
    val resources: List<String>,
    val resourcesStamp: String,
    val partial: String?,
    val backported: List<String>,
    val folders: LintFolders,
)

/**
 * A module's test and test-fixture source directories, as the build's lint task names them to lint.
 *
 * @property unitTests those of unit tests
 * @property instrumentedTests those of instrumented tests
 * @property testFixtures those of test fixtures
 */
class LintFolders(
    val unitTests: List<String>,
    val instrumentedTests: List<String>,
    val testFixtures: List<String>,
)

/** A file's [content] at [path]. */
class LintSource(
    val path: String,
    val content: String
)
