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

import org.gradle.api.Project
import org.gradle.api.reporting.ReportingExtension
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.testing.jacoco.plugins.JacocoCoverageReport
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

/**
 * Measures with JaCoCo which lines of the project's main sources its tests run, and reports them after every test run under
 * `build/reports/jacoco`.
 */
fun Project.measured() {
    pluginManager.apply("jacoco")

    tasks.named("test") {
        finalizedBy("jacocoTestReport")
    }

    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn("test")
    }
}

/** Fails the project's `check` when its own tests run fewer than [minimum] of its lines, a fraction such as `0.9`. */
fun Project.coverage(minimum: String) {
    measured()

    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        dependsOn("test")
        violationRules {
            rule {
                limit {
                    counter = "LINE"
                    this.minimum = minimum.toBigDecimal()
                }
            }
        }
    }

    tasks.named("check") {
        dependsOn("jacocoTestCoverageVerification")
    }
}

/**
 * Reports which lines of every measured project's main sources are run, and fails the build's `check` when too few are. A
 * module's code that another module's tests run counts.
 *
 * `build/reports/jacoco/testCodeCoverageReport` is of the tests of all projects, which have to run [tests] of the lines, a
 * fraction such as `0.9`. `build/reports/jacoco/regressionTestCodeCoverageReport` adds what the regression suite runs, in its
 * own JVM and in the worker it starts, and with it [all] of the lines have to be run. Where the suite skipped its commands
 * because the machine lacks what they need, the worker ran nothing and only [tests] is checked.
 */
fun Project.buildCoverage(tests: String, all: String) {
    pluginManager.apply("jacoco-report-aggregation")
    subprojects.forEach { dependencies.add("jacocoAggregation", dependencies.project(mapOf("path" to it.path))) }
    val reports = extensions.getByType<ReportingExtension>().reports
    reports.register<JacocoCoverageReport>("testCodeCoverageReport") { testSuiteName.set("test") }
    reports.register<JacocoCoverageReport>("regressionTestCodeCoverageReport") { testSuiteName.set(REGRESSION_SUITE) }
    val tested = tasks.named<JacocoReport>("testCodeCoverageReport")
    val everything = tasks.named<JacocoReport>("regressionTestCodeCoverageReport")
    listOf(tested, everything).forEach { report ->
        report.configure {
            val compiled = files(classDirectories.from.toList())
            classDirectories.setFrom(compiled.asFileTree.matching { exclude(COMPILED_TWICE) })
        }
    }
    val regression = files(everything.map { it.executionData.from.toList() })
    everything.configure {
        executionData.from(tested.map { it.executionData })
    }
    val verifications =
        listOf(tested to tests, everything to all).map { (report, minimum) ->
            tasks.register<JacocoCoverageVerification>(report.name.removeSuffix("Report") + "Verification") {
                executionData.from(report.map { it.executionData })
                classDirectories.from(report.map { it.classDirectories })
                sourceDirectories.from(report.map { it.sourceDirectories })
                violationRules {
                    rule {
                        limit {
                            counter = "LINE"
                            this.minimum = minimum.toBigDecimal()
                        }
                    }
                }
            }
        }
    verifications.last().configure {
        onlyIf("the regression suite ran its worker") { regression.any { it.name == WORKER_COVERAGE && it.exists() } }
    }
    tasks.named("check") {
        dependsOn(tested, everything, verifications)
    }
}

/** The name of the test suite that runs the regression commands, in the project that has one. */
const val REGRESSION_SUITE = "regressionTest"

/** The name of the file the worker the regression suite starts leaves its coverage in, under its project's `build/jacoco`. */
const val WORKER_COVERAGE = "regressionWorker.exec"

/** The classes each tool half compiles for itself from the sources they share, which JaCoCo cannot tell apart by name. */
private const val COMPILED_TWICE = "com/toasttab/entangler/analyzer/shared/**"
