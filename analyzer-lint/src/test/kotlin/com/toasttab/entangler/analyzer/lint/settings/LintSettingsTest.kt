package com.toasttab.entangler.analyzer.lint.settings

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.CONTRACT
import com.toasttab.entangler.analyzer.api.tool.foreign
import com.toasttab.entangler.analyzer.api.tool.reachable
import org.junit.jupiter.api.Test

private val SHARED = setOf(CONTRACT, LintSettings::class.java.packageName)

class LintSettingsTest {
    @Test
    fun `lint's settings name only types that the two halves share, which are the JDK's, the contract's and the settings' own`() {
        assertThat(foreign(reachable(listOf(LintSettings::class.java), SHARED), SHARED)).isEmpty()
    }
}
