package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.LintAnalyzer
import com.toasttab.entangler.engine.Plan
import org.junit.jupiter.api.Test

private const val ROOT = """{"path": ":", "dir": ""}"""
private const val UNREAD =
    """{"path": ":app", "dir": "app", "lint": {"agp": "9.5.1", "models": ["app/build/model/debug"], "unread": ["screenshotTest"]}}"""

private fun missingClasspath(app: String): String? {
    val engine = SyncedEngine(ROOT, app)
    engine.host.classpath(engine.target("app/src/main/kotlin/A.kt", "class A\n")) { return it.reason }
    return null
}

class HostTest {
    @Test
    fun `a module that does not run Android lint has no classpath, and says why`() {
        val reason = missingClasspath("""{"path": ":app", "dir": "app"}""")

        assertThat(reason).isEqualTo("app does not run Android lint, whose model is where a classpath comes from")
    }

    @Test
    fun `lint does not apply to a source set that none of the build's lint tasks is for`() {
        val engine = SyncedEngine(ROOT, UNREAD)
        val lint = LintAnalyzer(engine.host)

        assertThat(lint.plan(engine.target("app/src/screenshotTestDebug/kotlin/Shot.kt", "class Shot\n"))).isEqualTo(Plan.NotApplicable)
        assertThat(lint.plan(engine.target("app/src/main/kotlin/A.kt", "class A\n"))).isNotEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `a module whose lint model no worktree has built has no classpath yet`() {
        val app = """{"path": ":app", "dir": "app", "lint": {"agp": "9.5.1", "models": ["app/build/model/debug"]}}"""

        assertThat(missingClasspath(app)).isEqualTo("no worktree has built a lint model that covers app/src/main")
    }
}
