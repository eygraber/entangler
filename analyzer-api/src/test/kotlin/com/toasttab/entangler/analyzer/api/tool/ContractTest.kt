package com.toasttab.entangler.analyzer.api.tool

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val SHARED = setOf(CONTRACT)

class ContractTest {
    @Test
    fun `a signature names only types that the two halves of an analyzer share, which are the JDK's and the contract's own`() {
        assertThat(foreign(reachable(listOf(ToolHalf::class.java), SHARED), SHARED)).isEmpty()
    }

    @Test
    fun `the types looked at include those named only inside a list, nested in another, or as part of a reply`() {
        val inside = listOf(ToolFinding::class.java, CompileError::class.java, CompileError.Companion::class.java, Rewrite::class.java)

        assertThat(reachable(listOf(ToolHalf::class.java), SHARED)).containsAtLeastElementsIn(inside)
    }
}
