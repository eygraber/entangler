package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.PrintMessage

/** What ends the program with [message] on its error stream and status 1. */
fun refusal(message: String): PrintMessage =
    PrintMessage(message, statusCode = 1, printError = true)
