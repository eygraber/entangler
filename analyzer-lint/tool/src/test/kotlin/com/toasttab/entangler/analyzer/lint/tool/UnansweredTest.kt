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

package com.toasttab.entangler.analyzer.lint.tool

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.ide.common.resources.ResourceItem
import com.android.ide.common.resources.ResourceRepository
import com.android.resources.ResourceType
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.EnumSet

private const val THEIRS = "row_of_a_library"
private const val OURS = "row"

private class Inflates : Detector() {
    fun ask(resources: ResourceRepository, name: String): Int =
        resources.getResources(ResourceNamespace.TODO(), ResourceType.LAYOUT, name).size
}

private class Casts : Detector() {
    fun ask(resources: ResourceRepository, name: String): Int =
        resources.getResources(ResourceNamespace.TODO(), ResourceType.LAYOUT, name).size
}

private val ITEM = stand<ResourceItem> { null }

/** Resources that hold nothing but the layout [OURS]. */
private val MODULE = stand<ResourceRepository> { arguments -> if (arguments?.get(2) == OURS) listOf(ITEM) else emptyList<ResourceItem>() }

/** A stand-in for a [T] that passes each method's arguments to [answer] and returns its result. */
private inline fun <reified T> stand(crossinline answer: (Array<Any?>?) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, _, arguments -> answer(arguments) } as T

private fun issue(detector: Class<out Detector>, scope: EnumSet<Scope>): Issue {
    val id = detector.simpleName
    return Issue.create(id, id, id, Category.CORRECTNESS, 5, Severity.WARNING, Implementation(detector, scope, Scope.JAVA_FILE_SCOPE))
}

private val INFLATION = issue(Inflates::class.java, Scope.JAVA_AND_RESOURCE_FILES)
private val CAST = issue(Casts::class.java, Scope.JAVA_AND_RESOURCE_FILES)
private val SOURCE_ONLY = issue(Inflates::class.java, Scope.JAVA_FILE_SCOPE)

private fun layout(name: String): () -> List<Pair<ResourceType, String>> =
    { listOf(ResourceType.LAYOUT to name) }

class UnansweredTest {
    private val unanswered = Unanswered()
    private val resources = unanswered.noting(MODULE)

    @Test
    fun `a finding about code that names a resource its check asked for and was given none of is of nothing the check read`() {
        assertThat(Inflates().ask(resources, THEIRS)).isEqualTo(0)

        assertThat(unanswered.explains(INFLATION, layout(THEIRS))).isTrue()
    }

    @Test
    fun `a finding about a resource the check was given stands`() {
        assertThat(Inflates().ask(resources, OURS)).isEqualTo(1)

        assertThat(unanswered.explains(INFLATION, layout(OURS))).isFalse()
    }

    @Test
    fun `a finding stands when its code names another resource than the one asked for, or one of another type`() {
        Inflates().ask(resources, THEIRS)

        assertThat(unanswered.explains(INFLATION, layout(OURS))).isFalse()
        assertThat(unanswered.explains(INFLATION) { listOf(ResourceType.MENU to THEIRS) }).isFalse()
        assertThat(unanswered.explains(INFLATION) { emptyList() }).isFalse()
    }

    @Test
    fun `a finding stands when another check was the one that asked`() {
        Casts().ask(resources, THEIRS)

        assertThat(unanswered.explains(INFLATION, layout(THEIRS))).isFalse()
        assertThat(unanswered.explains(CAST, layout(THEIRS))).isTrue()
    }

    @Test
    fun `a finding of an issue whose check reads no resource files stands`() {
        Inflates().ask(resources, THEIRS)

        assertThat(unanswered.explains(SOURCE_ONLY, layout(THEIRS))).isFalse()
    }

    @Test
    fun `what is asked on no check's behalf explains no finding`() {
        assertThat(resources.getResources(ResourceNamespace.TODO(), ResourceType.LAYOUT, THEIRS)).isEmpty()

        assertThat(unanswered.explains(INFLATION, layout(THEIRS))).isFalse()
    }
}
