package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.session.gradleTaskPaths
import com.toasttab.entangler.session.gradleTasks
import org.junit.jupiter.api.Test

class GradleTasksTest {
    @Test
    fun `tasks are named without their project paths`() {
        val command =
            "./gradlew :sample:utils:spotlessApply :sample:utils:testDebugUnitTest " +
                "--tests 'com.example.sample.ledger.*' --no-watch-fs -q"

        assertThat(gradleTasks(command)).containsExactly("spotlessApply", "testDebugUnitTest").inOrder()
    }

    @Test
    fun `tasks are also named as the command names them, with the project paths it gives`() {
        assertThat(gradleTaskPaths("./gradlew :app:lintDebug lint -x :app:detekt")).containsExactly(":app:lintDebug", "lint").inOrder()
    }

    @Test
    fun `option values and excluded tasks are not asked for`() {
        val command = "cd /repo && ./gradlew --console plain spotlessApply check -x detekt 2>&1 | tail -5"

        assertThat(gradleTasks(command)).containsExactly("spotlessApply", "check").inOrder()
        assertThat(gradleTasks("./gradlew help --task detekt")).containsExactly("help")
    }

    @Test
    fun `a gradle pointed at another directory asks for nothing here`() {
        assertThat(gradleTasks("./gradlew -p build-tools spotlessApply")).isEmpty()
        assertThat(gradleTasks("./gradlew --project-dir ../other detekt; ./gradlew lint")).containsExactly("lint")
    }

    @Test
    fun `every invocation in a command counts`() {
        assertThat(gradleTasks("gradle detekt; ./gradlew --no-daemon lint && echo done")).containsExactly("detekt", "lint").inOrder()
    }

    @Test
    fun `gradle behind an environment setting, a wrapper or a parenthesis is still an invocation`() {
        assertThat(gradleTasks("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt")).containsExactly("detekt")
        assertThat(gradleTasks("(cd /repo && /repo/gradlew lint)")).containsExactly("lint")
    }

    @Test
    fun `gradle named inside a quoted string or a heredoc is not run`() {
        assertThat(gradleTasks("""claude -p "then run: ./gradlew :app:spotlessCheck :app:detekt ." --model x""")).isEmpty()
        assertThat(gradleTasks("git commit -m 'run ./gradlew detekt first'; echo ./gradlew lint")).isEmpty()
        assertThat(gradleTasks("cat > notes.md <<'EOF' && ./gradlew check\nrun\n./gradlew detekt\nEOF\n")).containsExactly("check")
    }

    @Test
    fun `a command that only mentions gradle files asks for nothing`() {
        assertThat(gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd")).isEmpty()
    }
}
