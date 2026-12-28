package com.toasttab.entangler.analyzer.spotless

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Host

/** Spotless, for the worker to find. */
internal class SpotlessProvider : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> =
        listOf(SpotlessAnalyzer(host))
}
