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

package com.toasttab.entangler.regression.extension.sync

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.at
import org.junit.jupiter.api.Test

class SampleReaderTest {
    private val checkout = Checkout()

    @Test
    fun `a project with the task sampleCheck is reported as checked, and the task as one that runs the sample analyzer alone`() {
        val app = checkout.child("app")
        app.tasks.register("sampleCheck")

        val reported = checkout.reported(app)

        assertThat(reported.at("sections")["sample"]).isEqualTo(mapOf("path" to ":app", "checked" to true))
        assertThat(reported.at("tasks")).containsExactly("sampleCheck", listOf("sample"))
    }

    @Test
    fun `a project without the task is reported as not checked, and no task of its is the sample analyzer's`() {
        checkout.project.tasks.register("check")

        val reported = checkout.reported()

        assertThat(reported.at("sections")["sample"]).isEqualTo(mapOf("path" to ":", "checked" to false))
        assertThat(reported.at("tasks")).isEmpty()
    }
}
