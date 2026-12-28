package com.toasttab.entangler.analyzer.detekt.settings

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.CONTRACT
import com.toasttab.entangler.analyzer.api.tool.foreign
import com.toasttab.entangler.analyzer.api.tool.reachable
import org.junit.jupiter.api.Test

private val SHARED = setOf(CONTRACT, DetektSettings::class.java.packageName)

class DetektSettingsTest {
    @Test
    fun `detekt's settings name only types that the two halves share, which are the JDK's, the contract's and the settings' own`() {
        assertThat(foreign(reachable(listOf(DetektSettings::class.java), SHARED), SHARED)).isEmpty()
    }
}
