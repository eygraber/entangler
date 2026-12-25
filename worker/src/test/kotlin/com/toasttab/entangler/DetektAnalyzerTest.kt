package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.protocol.DetektProtocol
import com.toasttab.entangler.engine.DetektAnalyzer
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.engine.Plan
import org.junit.jupiter.api.Test
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SOURCE = "app/src/main/kotlin/A.kt"

private fun app(configs: String): String =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "detekt": {"version": "2.0.0", "plugins": [], "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": [$configs], "sources": [{"path": "app/src/main/kotlin"}]}
    ]}}"""

class DetektAnalyzerTest {
    private fun plan(configs: String, present: List<String>): Plan {
        val engine = SyncedEngine(ROOT_PROJECT, app(configs))
        engine.host.home.tools.resolve("detekt-2.0.0").createDirectories()
        present.forEach { engine.synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText("") }
        val loaders = Loaders(DetektProtocol::class.java, "no bridge is asked for")
        return DetektAnalyzer(false, engine.host, loaders).plan(engine.target(SOURCE, "class A\n"))
    }

    @Test
    fun `a task that names no config runs on detekt's own`() {
        assertThat(plan("", emptyList())).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `a task runs on the configs it names`() {
        val both = listOf("config/detekt.yml", "config/more.yml")

        assertThat(plan(""""config/detekt.yml", "config/more.yml"""", both)).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `a task is skipped when the checkout lacks a config it names`() {
        val skipped = plan(""""config/detekt.yml", "config/more.yml"""", listOf("config/detekt.yml")) as Plan.Skip

        assertThat(skipped.reason).endsWith("config/more.yml is gone, a config of detekt")
    }
}
