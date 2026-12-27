package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path

/** A command named [name] that works in the project a project file describes, on [machine]. */
internal abstract class ProjectCommand(
    protected val machine: Machine,
    name: String,
) : CliktCommand(name = name) {
    private val file by option("--project", help = "The project file").path().required()

    /** The project file the command was given. */
    protected fun project(): ProjectFile =
        ProjectFile(file, machine.home)
}
