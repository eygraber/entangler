package com.toasttab.entangler.engine

import com.toasttab.entangler.analyzer.api.Verdict
import java.time.Duration

/**
 * What one analyzer run concluded, and what it cost.
 *
 * @property took how long the run took once it had a thread, which includes waiting its turn for a kept compiler session
 * @property cached whether this is the result as kept from the run, for a request that came after it
 */
internal class Analysis(
    val verdict: Verdict,
    val took: Duration,
    val cached: Boolean
) {
    /** Whether the run had to build the compiler session it used, which a request answered from what was kept did not. */
    val cold = verdict.cold && !cached

    fun asCached(): Analysis =
        Analysis(verdict, took, true)
}
