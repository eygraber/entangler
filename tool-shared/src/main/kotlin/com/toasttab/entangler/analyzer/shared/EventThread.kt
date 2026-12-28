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

package com.toasttab.entangler.analyzer.shared

import com.intellij.util.ui.EDT

/**
 * Tells the IntelliJ platform classes of this class loader that no running thread is the event dispatch thread.
 *
 * Every entry into the analysis API asks whether the caller is that thread. Until the platform has been told which thread it is,
 * each question goes to AWT, which answers under locks shared by the whole JVM, so analyses running at the same time queue on them.
 */
internal object EventThread {
    fun retire() {
        Thread
            .ofVirtual()
            .name("retired-event-thread")
            .start {
                try {
                    EDT.updateEdt()
                } catch (failure: LinkageError) {
                    System.err.println("entangler: analyses running at the same time will queue on AWT locks: $failure")
                }
            }
            .join()
    }
}
