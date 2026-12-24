package com.toasttab.entangler

import com.toasttab.entangler.session.gradleTasks
import com.toasttab.entangler.session.withoutTasks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val CHECKS = setOf("spotlessCheck", "detekt")
private val FORMATS = setOf("spotlessApply")

private fun without(command: String): String? =
    withoutTasks(command, CHECKS, FORMATS, "format")

class GradleTasksTest {
    @Test
    fun `tasks are named without their project paths`() {
        val command = "./gradlew :sample:utils:spotlessApply :sample:utils:testDebugUnitTest --tests 'com.example.sample.ledger.*' --no-watch-fs -q"

        assertEquals(listOf("spotlessApply", "testDebugUnitTest"), gradleTasks(command))
    }

    @Test
    fun `option values and excluded tasks are not asked for`() {
        val command = "cd /repo && ./gradlew -p build-tools spotlessApply check -x detekt 2>&1 | tail -5"

        assertEquals(listOf("spotlessApply", "check"), gradleTasks(command))
    }

    @Test
    fun `every invocation in a command counts`() {
        assertEquals(listOf("detekt", "lint"), gradleTasks("gradle detekt; ./gradlew --no-daemon lint && echo done"))
    }

    @Test
    fun `gradle behind an environment setting, a wrapper or a parenthesis is still an invocation`() {
        assertEquals(listOf("detekt"), gradleTasks("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt"))
        assertEquals(listOf("lint"), gradleTasks("(cd /repo && /repo/gradlew lint)"))
    }

    @Test
    fun `gradle named inside a quoted string or a heredoc is not run`() {
        assertEquals(emptyList(), gradleTasks("""claude -p "then run: ./gradlew :app:spotlessCheck :app:detekt ." --model x"""))
        assertEquals(emptyList(), gradleTasks("git commit -m 'run ./gradlew detekt first'; echo ./gradlew lint"))
        assertEquals(listOf("check"), gradleTasks("cat > notes.md <<'EOF' && ./gradlew check\nrun\n./gradlew detekt\nEOF\n"))
    }

    @Test
    fun `tasks are taken out and the rest of the command stays as it was`() {
        val command = "cd /r && ./gradlew :m:spotlessCheck :m:detekt :m:testDebugUnitTest --tests 'a.*' 2>&1 | tail -5"

        assertEquals("cd /r && ./gradlew :m:testDebugUnitTest --tests 'a.*' 2>&1 | tail -5", without(command))
    }

    @Test
    fun `an invocation left with no task becomes a command that does nothing`() {
        assertEquals("cd /r && true 2>&1 | tail -5; echo done", without("cd /r && ./gradlew :m:spotlessCheck :m:detekt 2>&1 | tail -5; echo done"))
        assertEquals("true", without("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt --no-daemon"))
    }

    @Test
    fun `a formatting task is swapped for the formatter where it stood`() {
        assertEquals("format && ./gradlew -p tools check > log 2>&1; rc=${'$'}?", without("./gradlew -p tools spotlessApply check > log 2>&1; rc=${'$'}?"))
        assertEquals("cd /r && format", without("cd /r && ./gradlew spotlessApply"))
        assertEquals("format && ./gradlew test", without("./gradlew spotlessApply detekt test"))
    }

    @Test
    fun `a task given an option of its own is left to gradle`() {
        assertEquals(listOf("spotlessCheck"), gradleTasks("./gradlew spotlessCheck detekt --auto-correct"))
        assertEquals("./gradlew detekt --continue --rerun", without("./gradlew spotlessCheck detekt --continue --rerun"))
        assertNull(without("./gradlew detekt --dry-run"))
    }

    @Test
    fun `a dry run is left to gradle whole`() {
        assertEquals(emptyList(), gradleTasks("./gradlew -m testDebugUnitTest detekt"))
        assertNull(without("./gradlew spotlessCheck detekt testDebugUnitTest --dry-run"))
    }

    @Test
    fun `a task followed only by options of gradle itself is taken out`() {
        assertEquals("./gradlew --continue -Pfast -x lint --console=plain test", without("./gradlew detekt --continue -Pfast -x lint --console=plain test"))
    }

    @Test
    fun `a word that may be the value of an option is not a task`() {
        assertEquals(emptyList(), gradleTasks("./gradlew help --task detekt"))
        assertNull(without("./gradlew --some-option detekt"))
        assertEquals("true", without("./gradlew --offline -Dkotlin.daemon=false --max-workers=2 detekt"))
    }

    @Test
    fun `a task with an option of its own keeps the invocation when the rest is taken out`() {
        assertEquals("./gradlew connectedCheck --flavor demo", without("./gradlew spotlessCheck connectedCheck --flavor demo"))
    }

    @Test
    fun `a command that asks for none of the tasks is left alone`() {
        assertNull(without("./gradlew :app:assembleDebug && git commit -m 'run ./gradlew detekt'"))
        assertNull(without("cat > notes.md <<'EOF'\n./gradlew detekt\nEOF\n"))
    }

    @Test
    fun `a command that only mentions gradle files asks for nothing`() {
        assertEquals(emptyList(), gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd"))
    }
}
