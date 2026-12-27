package com.toasttab.entangler.regression

/** Counts what held and what did not, and says so line by line through [print]. */
internal class Checks(
    private val print: (String) -> Unit
) {
    private var failed = 0

    /** Prints whether [what] [held], with the first lines of [detail] when it did not. Returns [held]. */
    fun expect(held: Boolean, what: String, detail: Any? = ""): Boolean {
        print("${if (held) "ok  " else "FAIL"}  $what")
        if (!held) {
            failed++
            detail.toString().trimEnd().split("\n").take(DETAIL_LINES).forEach { print("        " + it.take(DETAIL_WIDTH)) }
        }
        return held
    }

    /** Prints the outcome and returns the exit status for it: 0 when everything held. */
    fun finish(): Int {
        print(if (failed == 0) "all held" else "$failed did not hold")
        return if (failed == 0) 0 else 1
    }
}

private const val DETAIL_LINES = 12
private const val DETAIL_WIDTH = 200
