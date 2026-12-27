package com.toasttab.entangler.regression

/** The scratch file the commands write into the to-do app, and what the app's rules say of each content it is given. */
internal object Scratch {
    const val SOURCE_DIRECTORY = "app/src/main/kotlin/com/example/todo"
    const val MODULE = ":app"
    const val PACKAGE = "com.example.todo"
    const val NAME = "EntanglerRegression"
    const val RELATIVE = "$SOURCE_DIRECTORY/$NAME.kt"

    /** A class with no KDoc that calls what the app's oldest Android does not have: detekt wants the KDoc and lint forbids the call. */
    const val PROBLEMS = "package $PACKAGE\n\nclass $NAME {\n    fun now(): Long = java.time.Instant.now().toEpochMilli()\n}\n"
    const val DETEKT_RULE = "UndocumentedPublicClass"
    const val LINT_RULE = "NewApi"

    /** [PROBLEMS] with a call that cannot be on null, which only detekt with type resolution can tell. */
    val TYPED_PROBLEMS = PROBLEMS.replace("}\n", "\n    fun length(text: String): Int = text?.length ?: 0\n}\n")
    const val TYPED_RULE = "UnnecessarySafeCall"
    const val CLEAN =
        "package $PACKAGE\n\n/** Supplies timestamps. */\nclass $NAME {\n" +
            "    /** The current time in milliseconds since the Unix epoch. */\n" +
            "    fun now(): Long = System.currentTimeMillis()\n}\n"
    val UNFORMATTED = CLEAN.replace("fun now(): Long = System.currentTimeMillis()", "fun now( ) : Long   =  System.currentTimeMillis()")

    /** [PROBLEMS] as a merge leaves it when both sides changed the function: nothing an analyzer says of it holds. */
    val CONFLICTED =
        PROBLEMS
            .replace("    fun now", "<<<<<<< HEAD\n    fun now")
            .replace("}\n", "=======\n    fun now(): Long = 0\n>>>>>>> other\n}\n")
    val CHECK_TASKS = listOf("spotlessCheck", "detekt")

    /** The analyzers that check a Kotlin file of [MODULE]. */
    val ANALYZERS = listOf("lint", "detekt-tr", "detekt", "spotless")
    const val FORMAT_TASK = "spotlessApply"
}
