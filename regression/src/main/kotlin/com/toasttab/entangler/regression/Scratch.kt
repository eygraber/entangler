/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.regression

/** Scratch files written into the to-do app by the commands, with the expected findings for each. */
internal object Scratch {
    const val SOURCE_DIRECTORY = "app/src/main/kotlin/com/example/todo"
    const val MODULE = ":app"
    const val PACKAGE = "com.example.todo"
    const val NAME = "EntanglerRegression"
    const val RELATIVE = "$SOURCE_DIRECTORY/$NAME.kt"

    /**
     * A class without KDoc that calls an API unavailable on the app's minimum Android version: detekt requires KDoc; lint forbids
     * the call.
     */
    const val PROBLEMS = "package $PACKAGE\n\nclass $NAME {\n    fun now(): Long = java.time.Instant.now().toEpochMilli()\n}\n"
    const val DETEKT_RULE = "UndocumentedPublicClass"
    const val LINT_RULE = "NewApi"

    /** [PROBLEMS] with a call on a non-null receiver that only detekt with type resolution can identify. */
    val TYPED_PROBLEMS = PROBLEMS.replace("}\n", "\n    fun length(text: String): Int = text?.length ?: 0\n}\n")
    const val TYPED_RULE = "UnnecessarySafeCall"
    const val CLEAN =
        "package $PACKAGE\n\n/** Supplies timestamps. */\nclass $NAME {\n" +
            "    /** The current time in milliseconds since the Unix epoch. */\n" +
            "    fun now(): Long = System.currentTimeMillis()\n}\n"
    val UNFORMATTED = CLEAN.replace("fun now(): Long = System.currentTimeMillis()", "fun now( ) : Long   =  System.currentTimeMillis()")

    /** [PROBLEMS] with merge conflicts from changes to the function on both sides: analyzer results are unreliable. */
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

    /** The rules both analyzers must report for each scratch layout with violations. */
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
    const val EDITED_NAME = NAME + "Edited"
    const val EDITED_RELATIVE = "$SOURCE_DIRECTORY/$EDITED_NAME.kt"

    /** What a build script that ends with it gives every variant of the module to compile against, which the module did not have. */
    const val ADDED = "\ndependencies {\n    implementation(project(\":labels\"))\n}\n"

    /** A class that uses what [ADDED] gives every variant and what only the debug variant compiles against. */
    const val EDITED =
        "package $PACKAGE\n\nimport com.example.todo.debugtools.Probe\nimport com.example.todo.labels.Labels\n\n" +
            "/** Names the build. */\nclass $EDITED_NAME {\n" +
            "    /** What the build calls itself. */\n    fun name(): String = Labels.PREFIX + Probe.NAME\n}\n"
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
    const val MANIFEST_NAME = NAME + "Manifest"
    const val MANIFEST_RELATIVE = "$SOURCE_DIRECTORY/$MANIFEST_NAME.kt"

    /**
     * A class that calls an API needing a permission the app's manifest does not request, and posts a notification, which lint
     * forbids in an application that does not request the notification permission. Lint tells the first from the manifest a
     * build merges and the second only of a module that is an application.
     */
    const val MANIFEST_USES =
        "package $PACKAGE\n\nimport android.app.Notification\nimport android.app.NotificationManager\nimport android.os.Vibrator\n\n" +
            "/** Tells the person. */\nclass $MANIFEST_NAME {\n" +
            "    /** Buzzes [vibrator] briefly. */\n    fun buzz(vibrator: Vibrator) {\n        vibrator.vibrate(BRIEF)\n    }\n\n" +
            "    /** Posts [notification] through [manager]. */\n" +
            "    fun post(manager: NotificationManager, notification: Notification) {\n        manager.notify(1, notification)\n    }\n}\n\n" +
            "private const val BRIEF = 100L\n"
    const val PERMISSION_RULE = "MissingPermission"
    const val APPLICATION_RULE = "NotificationPermission"

    /** The app's manifest, and the line that asks for the permission [MANIFEST_USES] needs. */
    const val MANIFEST_FILE = "app/src/main/AndroidManifest.xml"
    const val PERMISSION = "    <uses-permission android:name=\"android.permission.VIBRATE\" />\n"

    const val SIBLINGS_NAME = NAME + "Siblings"
    const val SIBLINGS_RELATIVE = "$SOURCE_DIRECTORY/$SIBLINGS_NAME.kt"

    /**
     * A fragment the platform cannot recreate, which lint reports only by following the class to the base class declared in the
     * same file, and a call to an API newer than the app's minimum Android version, guarded by a version check that another
     * file of the module declares, which lint allows only when it reads that function's body.
     */
    const val SIBLINGS =
        "package $PACKAGE\n\nimport android.app.Fragment\n\n/** A screen's base. */\nabstract class ${SIBLINGS_NAME}Base : Fragment()\n\n" +
            "/** A screen that counts. */\nclass $SIBLINGS_NAME(\n    private val count: Int,\n) : ${SIBLINGS_NAME}Base() {\n" +
            "    /** The current time where the platform can tell it. */\n" +
            "    fun now(): Long = if (modern()) java.time.Instant.now().toEpochMilli() + count else 0\n}\n"
    const val SIBLINGS_RULE = "ValidFragment"
    const val GIVEN_NAME = NAME + "Given"
    const val GIVEN_RELATIVE = "$SOURCE_DIRECTORY/$GIVEN_NAME.kt"

    /**
     * A class that passes one number to an app string that takes two, reads a picture from a stream type the library does not
     * define, and inflates a platform layout with no parent. Lint tells the first from the module's resources and the second
     * from the library's annotation archive, both of which a build gives it beside the file. It says nothing of the third,
     * which it reports only for a layout it has read among the module's own.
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
    const val LATE_NAME = NAME + "LateTest"
    const val LATE_RELATIVE = "app/src/test/kotlin/com/example/todo/$LATE_NAME.kt"

    /**
     * An activity among the app's tests that passes one number to an app string that takes two, looks in [LAYOUT_RELATIVE] for
     * a view it does not have, and looks for the same view in a row inflated from that layout. A build's lint analyzes tests
     * with none of the module's resources, so it says nothing of the first, and settles the second against the main sources'
     * resources when it reports. It gives tests none of the module's resource classes either, so the inflation does not
     * resolve and it says nothing of the third.
     */
    const val LATE =
        "package $PACKAGE\n\nimport android.app.Activity\nimport android.view.LayoutInflater\nimport android.view.View\n" +
            "import android.view.ViewGroup\n\n/** Uses the module's resources from a test. */\nclass $LATE_NAME : Activity() {\n" +
            "    /** How many tasks are left. */\n    fun left(): String = getString(R.string.tasks_left, 1)\n\n" +
            "    /** A view the content does not have. */\n    fun absent(): View {\n" +
            "        setContentView(R.layout.entangler_regression)\n" +
            "        return findViewById(R.id.entangler_regression_absent)\n    }\n\n" +
            "    /** A view the row [inflater] makes for [parent] does not have. */\n" +
            "    fun row(inflater: LayoutInflater, parent: ViewGroup): View {\n" +
            "        val row = inflater.inflate(R.layout.entangler_regression, parent, false)\n" +
            "        return row.findViewById(R.id.entangler_regression_absent)\n    }\n}\n"
    const val LATE_RULE = "MissingInflatedId"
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

    /** The analyzers that check Kotlin files in [MODULE]. */
    val ANALYZERS = listOf("lint", "detekt-tr", "detekt", "spotless")
    const val FORMAT_TASK = "spotlessApply"
    const val LINT_TASK = "lintDebug"
}
