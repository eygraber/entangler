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

package com.toasttab.entangler.engine

import com.toasttab.entangler.analyzer.api.Verdict
import java.time.Duration

/**
 * What one analyzer run concluded, and what it cost.
 *
 * @property took how long the run took once it had a thread, which includes waiting its turn for a kept compiler session
 * @property cached whether this is the result as kept from the run, for a request that came after it
 */
internal class Analysis(
    val verdict: Verdict,
    val took: Duration,
    val cached: Boolean
) {
    /** Whether the run had to build the compiler session it used, which a request answered from what was kept did not. */
    val cold = verdict.cold && !cached

    fun asCached(): Analysis =
        Analysis(verdict, took, true)
}
