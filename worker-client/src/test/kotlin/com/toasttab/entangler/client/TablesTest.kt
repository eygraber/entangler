package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TablesTest {
    @Test
    fun `a table has a header, a rule and a line for each row, and ends with an empty line`() {
        assertThat(table(listOf("A", "B"), listOf(listOf("x", 1), listOf("y", 2)))).isEqualTo("| A | B |\n|---|---|\n| x | 1 |\n| y | 2 |\n\n")
        assertThat(table(listOf("A"), emptyList())).isEqualTo("| A |\n|---|\n\n")
    }

    @Test
    fun `a table's lines are its header, its rule and its rows`() {
        assertThat(tableLines(listOf("A", "B"), listOf(listOf("x", 1.5)))).containsExactly("| A | B |", "|---|---|", "| x | 1.5 |").inOrder()
        assertThat(tableRow(listOf("only"))).isEqualTo("| only |")
    }
}
