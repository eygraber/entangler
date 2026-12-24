package com.toasttab.entangler.engine

import java.util.concurrent.locks.LockSupport

/**
 * Keeps one thread busy for [nanos] after each [touch], and does nothing when [nanos] is zero.
 *
 * A processor that has been idle for a fifth of a second runs at about half speed for the next 50 ms, which is most of one
 * analysis. One busy thread prevents that, at the cost of one core for as long as it stays busy.
 */
internal class KeepWarm(private val nanos: Long) {
    @Volatile
    private var until = 0L
    private val thread = if (nanos > 0) Thread.ofPlatform().name("keep-warm").daemon(true).start(::run) else null

    fun touch() {
        if (thread != null) {
            until = System.nanoTime() + nanos
            LockSupport.unpark(thread)
        }
    }

    private fun run() {
        while (true) {
            if (System.nanoTime() < until) {
                Thread.onSpinWait()
            } else {
                LockSupport.park(this)
            }
        }
    }
}
