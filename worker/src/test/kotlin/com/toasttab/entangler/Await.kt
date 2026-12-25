package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat

/** Waits up to twenty seconds for [done] to hold, and fails when it never does. */
internal fun await(done: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 20_000
    while (!done() && System.currentTimeMillis() < deadline) {
        Thread.sleep(20)
    }
    assertThat(done()).isTrue()
}
