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
    const val LAYOUT_RELATIVE = "app/src/main/res/layout/entangler_regression.xml"

    /**
     * A layout with an image that has no description, an id given twice and a hardcoded text, each of which the app's lint
     * forbids, and a text size in a unit it only warns of.
     */
    val LAYOUT_PROBLEMS =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:orientation="horizontal">

            <ImageView
                android:id="@+id/entangler_regression"
                android:layout_width="24dp"
                android:layout_height="24dp" />

            <TextView
                android:id="@+id/entangler_regression"
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1"
                android:text="Planted"
                android:textSize="12dp" />

        </LinearLayout>

        """.trimIndent()
    val LAYOUT_RULES = listOf("ContentDescription", "DuplicateIds", "HardcodedText")

    /** A layout lint finds nothing in but its place. */
    val LAYOUT_CLEAN =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <Space xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="8dp" />

        """.trimIndent()

    /** [LAYOUT_RELATIVE] for a wide screen: with it there, lint finds nothing in this one. */
    const val WIDE_RELATIVE = "app/src/main/res/layout-land/entangler_regression.xml"

    /** A layout for a wide screen that has none for other screens, which lint forbids. */
    const val ALONE_RELATIVE = "app/src/main/res/layout-land/entangler_regression_alone.xml"
    const val ALONE_RULE = "MissingDefaultResource"

    const val IDS_RELATIVE = "app/src/main/res/layout/entangler_regression_ids.xml"

    /**
     * A layout that places one view below a view of [LAYOUT_RELATIVE], which is no sibling of it, and another below a view no
     * layout has. Lint tells the two apart only when it reads the module's other layouts.
     */
    val LAYOUT_IDS =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <RelativeLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <Space
                android:layout_width="8dp"
                android:layout_height="8dp"
                android:layout_below="@id/entangler_regression" />

            <Space
                android:layout_width="8dp"
                android:layout_height="8dp"
                android:layout_below="@+id/entangler_regression_absent" />

        </RelativeLayout>

        """.trimIndent()
    val IDS_RULES = listOf("NotSibling", "UnknownId")

    /** The scratch layouts, each with what it holds. */
    val LAYOUTS =
        mapOf(LAYOUT_RELATIVE to LAYOUT_PROBLEMS, WIDE_RELATIVE to LAYOUT_CLEAN, ALONE_RELATIVE to LAYOUT_CLEAN, IDS_RELATIVE to LAYOUT_IDS)

    /** The rules both must report in each scratch layout that breaks any. */
    val LAYOUT_PLANTED = mapOf(LAYOUT_RELATIVE to LAYOUT_RULES, ALONE_RELATIVE to listOf(ALONE_RULE), IDS_RELATIVE to IDS_RULES)
    const val VARIANT_NAME = NAME + "Variant"
    const val VARIANT_RELATIVE = "$SOURCE_DIRECTORY/$VARIANT_NAME.kt"

    /** A class that uses what only the app's debug variant compiles against, so it compiles for that variant and not for release. */
    const val VARIANT =
        "package $PACKAGE\n\nimport com.example.todo.debugtools.Probe\n\n/** Names the build. */\nclass $VARIANT_NAME {\n" +
            "    /** What the build calls itself. */\n    fun name(): String = Probe.NAME\n}\n"

    /** The task that compiles the module's main sources for the variant [VARIANT] does not compile for, and that variant's name. */
    const val VARIANT_TASK = "compileReleaseKotlin"
    const val VARIANT_TOLD = "release"
    const val REFERENCE_NAME = NAME + "Reference"
    const val REFERENCE_RELATIVE = "$SOURCE_DIRECTORY/$REFERENCE_NAME.kt"

    /**
     * A class that passes a property of its own file, which holds a color, where the platform takes a string resource, which
     * lint forbids. Lint tells only when the reference to the property resolves to the property as Java sees it.
     */
    const val REFERENCE =
        "package $PACKAGE\n\nimport android.content.Context\n\n/** Names a color. */\nclass $REFERENCE_NAME {\n" +
            "    /** The name [context] has for a color. */\n" +
            "    fun name(context: Context): String = context.getString(COLOR)\n}\n\n" +
            "private val COLOR = android.R.color.black\n"
    const val REFERENCE_RULE = "ResourceType"
    const val GIVEN_NAME = NAME + "Given"
    const val GIVEN_RELATIVE = "$SOURCE_DIRECTORY/$GIVEN_NAME.kt"

    /**
     * A class that fills a string of the app's that takes two numbers with one, reads a picture from a kind of stream its
     * library has no name for, and inflates a layout of the platform's with no parent. Lint tells the first from the module's
     * resources and the second from the library's annotation archive, both of which a build gives it beside the file. It says
     * nothing of the third, which it reports only for a layout it has read among the module's own.
     */
    const val GIVEN =
        "package $PACKAGE\n\nimport android.content.Context\nimport android.view.LayoutInflater\nimport android.view.View\n" +
            "import androidx.exifinterface.media.ExifInterface\nimport java.io.InputStream\n\n" +
            "/** Uses what lint reads beside the file. */\nclass $GIVEN_NAME {\n" +
            "    /** How many tasks are left, as [context] words it. */\n" +
            "    fun left(context: Context): String = context.getString(R.string.tasks_left, 1)\n\n" +
            "    /** The details of the picture in [stream]. */\n" +
            "    fun details(stream: InputStream): ExifInterface = ExifInterface(stream, 5)\n\n" +
            "    /** A row of the platform's for [context]. */\n" +
            "    fun row(context: Context): View = LayoutInflater.from(context).inflate(android.R.layout.simple_list_item_1, null)\n}\n"
    val GIVEN_RULES = listOf("StringFormatMatches", "WrongConstant")
    const val FIXTURE_NAME = NAME + "Fixture"
    const val FIXTURE_RELATIVE = "app/src/testFixtures/kotlin/com/example/todo/$FIXTURE_NAME.kt"

    /**
     * A class among the app's test fixtures that calls what the app keeps for its tests. Lint forbids the call in main sources
     * and allows it in test fixtures, which a build marks as test sources.
     */
    const val FIXTURE =
        "package $PACKAGE\n\n/** Starts a test from no reminders. */\nclass $FIXTURE_NAME {\n" +
            "    /** Forgets what [reminders] counted. */\n    fun fresh(reminders: Reminders) = reminders.reset()\n}\n"
    val CHECK_TASKS = listOf("spotlessCheck", "detekt")

    /** The analyzers that check a Kotlin file of [MODULE]. */
    val ANALYZERS = listOf("lint", "detekt-tr", "detekt", "spotless")
    const val FORMAT_TASK = "spotlessApply"
    const val LINT_TASK = "lintDebug"
}
