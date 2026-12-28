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

package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Installation
import java.nio.file.Path

/** Where the evals find entangler: the copy [installed] for the user, and the checkout this program was built in. */
internal class Places(
    installed: () -> Installation,
    checkout: () -> Installation
) {
    /** The entangler whose hooks the user's harnesses run. */
    val installed: Installation by lazy(installed)

    /** What the models cost, for the sessions whose harness does not say. */
    val rates: Path by lazy { checkout().home.resolve("evals/rates.json") }
}
