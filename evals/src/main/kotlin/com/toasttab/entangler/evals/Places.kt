package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Installation
import java.nio.file.Path

/** Where the evals find entangler: the copy [installed] for the user, and the checkout this program was built in. */
internal class Places(
    installed: () -> Installation,
    checkout: () -> Installation
) {
    /** The entangler whose hooks the user's harnesses run. */
    val installed: Installation by lazy(installed)

    /** What the models cost, for the sessions whose harness does not say. */
    val rates: Path by lazy { checkout().home.resolve("evals/rates.json") }
}
