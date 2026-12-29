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
 * Reports under `build/reports/jacoco/testCodeCoverageReport` which lines of every measured project's main sources the tests
 * of all of them run, and fails the build's `check` when that is fewer than [minimum] of them, a fraction such as `0.9`. A
 * module's code that another module's tests run counts.
 */
fun Project.buildCoverage(minimum: String) {
    pluginManager.apply("jacoco-report-aggregation")
    subprojects.forEach { dependencies.add("jacocoAggregation", dependencies.project(mapOf("path" to it.path))) }
    extensions.getByType<ReportingExtension>().reports.register<JacocoCoverageReport>("testCodeCoverageReport") { testSuiteName.set("test") }
    val report = tasks.named<JacocoReport>("testCodeCoverageReport")
    report.configure {
        val compiled = files(classDirectories.from.toList())
        classDirectories.setFrom(compiled.asFileTree.matching { exclude(COMPILED_TWICE) })
    }
    val verification =
        tasks.register<JacocoCoverageVerification>("testCodeCoverageVerification") {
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
    tasks.named("check") {
        dependsOn(report, verification)
    }
}

/** The classes each tool half compiles for itself from the sources they share, which JaCoCo cannot tell apart by name. */
private const val COMPILED_TWICE = "com/toasttab/entangler/analyzer/shared/**"
