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

package com.toasttab.entangler.analyzer.lint.tool.gathered

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiMethod
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UQualifiedReferenceExpression

private const val PROBED = "Probed"

/** Reports each class the file declares whose name begins with `Probed`, having noted it among what the check gathers to judge the project by. */
class Gathers :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitClass(node: UClass) {
                val name = node.name?.takeIf { node.sourcePsi != null && it.startsWith(PROBED) } ?: return
                context.getPartialResults(GATHERS).map().put(name, true)
                context.report(GATHERS, node, context.getNameLocation(node), "gathered $name")
            }
        }
}

/** Reports each class the file declares whose name begins with `Probed`, having asked for the module's merged manifest. */
class ReadsManifest :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitClass(node: UClass) {
                val name = node.name?.takeIf { node.sourcePsi != null && it.startsWith(PROBED) } ?: return
                val merged = context.client.getMergedManifest(context.project)
                context.report(READS_MANIFEST, node, context.getNameLocation(node), "$name has a manifest: ${merged != null}")
            }
        }
}

/** Reports whether what follows the dot of each qualified name resolves to a method, as a check that asks what a call on a receiver calls does. */
class ResolvesQualified :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UQualifiedReferenceExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitQualifiedReferenceExpression(node: UQualifiedReferenceExpression) {
                val told = "${node.selector.sourcePsi?.text} resolves to a method: ${node.resolve() is PsiMethod}"
                context.report(RESOLVES_QUALIFIED, node, context.getLocation(node), told)
            }
        }
}

/** The checks lint loads from the jar the test makes of this package. */
class GatheringChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(GATHERS, READS_MANIFEST, RESOLVES_QUALIFIED)
}

private val GATHERS = planted("Gathers", Gathers::class.java)
private val READS_MANIFEST = planted("ReadsManifest", ReadsManifest::class.java)
private val RESOLVES_QUALIFIED = planted("ResolvesQualified", ResolvesQualified::class.java)

private fun planted(id: String, detector: Class<out Detector>): Issue =
    Issue.create(
        id,
        id,
        "Planted to tell what a run notes of a check that gathers across files, reads the merged manifest or resolves a call.",
        Category.CORRECTNESS,
        5,
        Severity.ERROR,
        Implementation(detector, Scope.JAVA_FILE_SCOPE),
    )
