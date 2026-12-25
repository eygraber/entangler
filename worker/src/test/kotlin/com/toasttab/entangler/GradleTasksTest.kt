package com.toasttab.entangler

import com.toasttab.entangler.session.gradleTasks
import kotlin.test.Test
import kotlin.test.assertEquals

class GradleTasksTest {
    @Test
    fun `tasks are named without their project paths`() {
        val command =
            "./gradlew :sample:utils:spotlessApply :sample:utils:testDebugUnitTest " +
                "--tests 'com.example.sample.ledger.*' --no-watch-fs -q"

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
    fun `a command that only mentions gradle files asks for nothing`() {
        assertEquals(emptyList(), gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd"))
    }
}
