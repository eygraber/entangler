package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Installation
import java.nio.file.Path

/** Where the evals find entangler: the copy installed for the user under [home], and the checkout this program was built in. */
internal class Places(
    home: String,
    checkout: () -> Installation
) {
    /** The entangler whose hooks the user's harnesses run. */
    val installed = Installation(Path.of(home, ".entangler"))

    /** The checkout that holds the evals' tasks, rates and results. */
    val checkout: Installation by lazy(checkout)

    /** The to-do app every session's workspace is copied from. */
    val fixture: Path by lazy { this.checkout.home.resolve("regression/todo") }
    val evals: Path by lazy { this.checkout.home.resolve("evals") }
    val tasks: Path by lazy { evals.resolve("tasks.json") }
    val rates: Path by lazy { evals.resolve("rates.json") }
    val acceptance: Path by lazy { evals.resolve("acceptance") }
    val template: Path by lazy { evals.resolve("var/template") }

    /** What records the to-do app the template was made from. */
    val stamp: Path by lazy { evals.resolve("var/template.sha256") }
    val runs: Path by lazy { evals.resolve("var/runs") }
    val results: Path by lazy { evals.resolve("var/results.jsonl") }
    val quality: Path by lazy { results.resolveSibling(QUALITY) }
}
