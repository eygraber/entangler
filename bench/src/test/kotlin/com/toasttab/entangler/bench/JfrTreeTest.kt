package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val THREADS = "analysis-.*"
private const val VISITOR = "com.example.rules.LongMethod\$Visitor.visit"

private fun samples(): Sequence<JfrEvent> =
    events(LISTING.lineSequence(), SAMPLES)

class JfrTreeTest {
    @Test
    fun `a frame is shown as its class and method`() {
        assertThat(short("com.example.Main.main")).isEqualTo("Main.main")
        assertThat(short("Main.main")).isEqualTo("Main.main")
        assertThat(short("(cut)")).isEqualTo("(cut)")
    }

    @Test
    fun `threads are listed by their samples, with those in native code`() {
        assertThat(threadCounts(samples()))
            .containsExactly(
                "      2  analysis-1                         0 in native code",
                "      1  analysis-2                         1 in native code",
                "      1  main                               0 in native code",
            ).inOrder()
    }

    @Test
    fun `the tree has each frame's share, joins frames that only call one another, and ends with the frames sampled`() {
        assertThat(callTree(samples(), THREADS, 2.0, null, 60, null))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code)",
                "100.0%  Thread.run",
                "   66.7%  LintBridge.analyze",
                "     33.3%  ApiDetector.visit",
                "     33.3%  FileInputStream.readBytes",
                "   33.3%  DetektBridge.analyze ... LongMethod\$Visitor.visit (2 frames)",
                "--- top self frames",
                " 33.3%  com.example.lint.checks.ApiDetector.visit",
                " 33.3%  java.io.FileInputStream.readBytes",
                " 33.3%  $VISITOR",
            ).inOrder()
    }

    @Test
    fun `a root starts the tree at the first frame that matches, and leaves out stacks without one`() {
        assertThat(callTree(samples(), THREADS, 2.0, "LintBridge", 60, null).take(4))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code), under LintBridge: 2",
                "100.0%  LintBridge.analyze",
                "   50.0%  ApiDetector.visit",
                "   50.0%  FileInputStream.readBytes",
            ).inOrder()
    }

    @Test
    fun `frames below the smallest share and the deepest level are not shown`() {
        assertThat(callTree(samples(), THREADS, 50.0, null, 60, null).subList(1, 4))
            .containsExactly("100.0%  Thread.run", "   66.7%  LintBridge.analyze", "--- top self frames")
            .inOrder()
        assertThat(
            callTree(samples(), THREADS, 2.0, null, 0, null).subList(1, 3)
        ).containsExactly("100.0%  Thread.run", "--- top self frames").inOrder()
    }

    @Test
    fun `a stack is cut at the first frame below the root whose class matches`() {
        assertThat(callTree(samples(), THREADS, 2.0, "LintBridge", 60, "Detector"))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code), under LintBridge: 2",
                "100.0%  LintBridge.analyze",
                "   50.0%  (cut)",
                "   50.0%  FileInputStream.readBytes",
                "--- top self frames",
                " 50.0%  (cut)",
                " 50.0%  java.io.FileInputStream.readBytes",
            ).inOrder()
        assertThat(callTree(samples(), THREADS, 2.0, "LintBridge", 60, "LintBridge")[2]).isEqualTo("   50.0%  ApiDetector.visit")
    }

    @Test
    fun `stacks with a frame matching a cut that begins with ! are left out`() {
        assertThat(callTree(samples(), THREADS, 2.0, "LintBridge", 60, "!Detector"))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code), under LintBridge: 2",
                "left out 1 of 2 samples with a frame matching Detector",
                "100.0%  LintBridge.analyze ... FileInputStream.readBytes (2 frames)",
                "--- top self frames",
                "100.0%  java.io.FileInputStream.readBytes",
            ).inOrder()
    }

    @Test
    fun `no samples make an empty tree`() {
        assertThat(
            callTree(samples(), "nothing", 2.0, null, 60, null)
        ).containsExactly("samples on nothing: 0 (0 in native code)", "--- top self frames").inOrder()
    }

    @Test
    fun `the command lists threads for -, and takes an empty argument as its default`() {
        val counts = JfrTree { LISTING.lineSequence() }.test(listOf("-"))
        val tree = JfrTree { LISTING.lineSequence() }.test(listOf(THREADS, "", "LintBridge", "", ""))
        val narrow = JfrTree { LISTING.lineSequence() }.test(listOf(THREADS, "60", "", "1", "!Detekt"))

        assertThat(counts.stdout.lines().first()).isEqualTo("      2  analysis-1                         0 in native code")
        assertThat(tree.stdout).isEqualTo(callTree(samples(), THREADS, 2.0, "LintBridge", 60, null).joinToString("\n", postfix = "\n"))
        assertThat(narrow.stdout).isEqualTo(callTree(samples(), THREADS, 60.0, null, 1, "!Detekt").joinToString("\n", postfix = "\n"))
        assertThat(JfrTree { emptySequence() }.test(emptyList<String>()).statusCode).isEqualTo(1)
    }
}
