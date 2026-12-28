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
        Thread.ofVirtual().name("retired-event-thread").start {
            try {
                EDT.updateEdt()
            } catch (failure: LinkageError) {
                System.err.println("entangler: analyses running at the same time will queue on AWT locks: $failure")
            }
        }.join()
    }
}
