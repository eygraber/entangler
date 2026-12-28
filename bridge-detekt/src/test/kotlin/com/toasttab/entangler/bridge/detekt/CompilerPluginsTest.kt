package com.toasttab.entangler.bridge.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.protocol.DetektCompiler
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private val directory = Files.createTempDirectory("compiler-plugins")
private val jar =
    directory.resolve("lib.jar").also {
        write(it, directory.resolve("work"), "Open" to "public @interface Open {}", "Experimental" to "public class Experimental {}")
    }
private val allOpen = System.getProperty("entangler.compilerPlugin")

private const val OPENED = "package app\n\n@lib.Open\nclass Base\n\nclass Derived : Base()\n\nfun f() {\n}\n"
private const val UNRESOLVED = "package app\n\nfun f() {\n}\n\nfun g(): Int = missing()\n"
private const val UNIMPLEMENTED = "package app\n\ninterface Stored {\n    fun store()\n}\n\nclass Tip : Stored\n\nfun f() {\n}\n"

private const val REGISTRAR = "org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"

/**
 * A plugin with the id [id] whose registrar does what [registers] says when the compiler asks it for its extensions. It is
 * compiled against a `PsiElement` under the name a compiler made for build tools has it by, which its jar leaves out.
 */
private fun plugin(name: String, id: String, registers: String, extra: String = ""): String {
    val work = directory.resolve(name).createDirectories()
    val source =
        work.resolve("Plugin.java").also {
            it.writeText(
                """
                import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
                import org.jetbrains.kotlin.config.CompilerConfiguration;
                import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar;
                import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter;

                public class Plugin extends CompilerPluginRegistrar {
                    public String getPluginId() { return "$id"; }
                    public boolean getSupportsK2() { return true; }
                    public void registerExtensions(ExtensionStorage storage, CompilerConfiguration configuration) {
                        $registers
                    }
                    $extra
                }
                """.trimIndent()
            )
        }
    val bundled =
        work.resolve("PsiElement.java").also {
            it.writeText("package org.jetbrains.kotlin.com.intellij.psi;\npublic interface PsiElement {}\n")
        }
    val output = work.resolve("classes").createDirectories()
    val classpath = System.getProperty("java.class.path")
    val sources = arrayOf(source.toString(), bundled.toString())
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", classpath, "-d", output.toString(), *sources)
    check(exit == 0) { "javac failed" }
    val made = work.resolve("plugin.jar")
    JarOutputStream(made.outputStream()).use { out ->
        Files.list(output).use { listed -> listed.filter { it.isRegularFile() }.toList() }.forEach { compiled ->
            out.putNextEntry(JarEntry(compiled.fileName.toString()))
            out.write(compiled.readBytes())
            out.closeEntry()
        }
        out.putNextEntry(JarEntry("META-INF/services/$REGISTRAR"))
        out.write("Plugin\n".toByteArray())
        out.closeEntry()
    }
    return made.toString()
}

private const val FAILS_LATER =
    """
    public static class Later extends FirExtensionRegistrar {
        protected void configurePlugin(FirExtensionRegistrar.ExtensionRegistrarContext context) {
            throw new NoSuchMethodError("made for another compiler");
        }
    }
    """

private fun compiler(plugins: List<String>, options: List<String> = emptyList(), whole: Boolean = true, arguments: List<String> = emptyList()) =
    DetektCompiler(null, null, arguments, plugins, options, whole)

private fun request(setup: String, content: String, compiler: DetektCompiler) =
    request(setup, directory, jar, content, compiler = compiler)

class CompilerPluginsTest {
    @Test
    fun `a file compiles with what a compiler plugin of its compile task makes of it, given the plugin's options`() {
        DetektBridge().use { bridge ->
            val plain = bridge.analyze(request("plain", OPENED, DetektCompiler.PLAIN))
            val unset = bridge.analyze(request("unset", OPENED, compiler(listOf(allOpen))))
            val option = "plugin:org.jetbrains.kotlin.allopen:annotation=lib.Open"
            val opened = bridge.analyze(request("opened", OPENED, compiler(listOf(allOpen), listOf(option))))

            assertThat(plain.errors.map { it.kind }).containsExactly("FINAL_SUPERTYPE")
            assertThat(unset.errors.map { it.kind }).containsExactly("FINAL_SUPERTYPE")
            assertThat(opened.errors).isEmpty()
            assertThat(opened.issues.map { it.rule }).contains("EmptyFunctionBlock")
        }
    }

    @Test
    fun `a file compiles with the compiler arguments of its compile task`() {
        DetektBridge().use { bridge ->
            val marked =
                "package app\n\n@RequiresOptIn\nannotation class Risky\n\n@Risky\nfun risky(): Int = 1\n\nfun f(): Int = risky()\n"

            val plain = bridge.analyze(request("no opt-in", marked, DetektCompiler.PLAIN))
            val opted = bridge.analyze(request("opt-in", marked, compiler(emptyList(), arguments = listOf("-opt-in", "app.Risky,app.Other"))))
            val strict = compiler(emptyList(), arguments = listOf("-Xexplicit-api=strict"))
            val explicit = bridge.analyze(request("explicit", "package app\n\nfun f(): Int = 1\n", strict))

            assertThat(plain.errors.map { it.kind }).containsExactly("OPT_IN_USAGE_ERROR")
            assertThat(opted.errors).isEmpty()
            assertThat(explicit.errors.map { it.kind }).containsExactly("NO_EXPLICIT_VISIBILITY_IN_API_MODE")
        }
    }

    @Test
    fun `an error a plugin that did not load may account for is none, and the rules run`() {
        val broken = plugin("broken", "app.broken", "throw new NoSuchMethodError(\"made for another compiler\");")
        DetektBridge().use { bridge ->
            val reply = bridge.analyze(request("broken", UNRESOLVED, compiler(listOf(broken))))
            val later = bridge.analyze(request("broken", UNRESOLVED, compiler(listOf(broken))))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.issues.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(later.reused).isTrue()
        }
    }

    @Test
    fun `a plugin known for what it implements accounts for members left unimplemented and for nothing else`() {
        val parcelize = plugin("parcelize", "org.jetbrains.kotlin.parcelize", "throw new NoSuchMethodError(\"made for another compiler\");")
        DetektBridge().use { bridge ->
            val unimplemented = bridge.analyze(request("parcelize", UNIMPLEMENTED, compiler(listOf(parcelize))))
            val unresolved = bridge.analyze(request("parcelize", UNRESOLVED, compiler(listOf(parcelize))))
            val plain = bridge.analyze(request("plain", UNIMPLEMENTED, DetektCompiler.PLAIN))

            assertThat(unimplemented.errors).isEmpty()
            assertThat(unimplemented.issues.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(unresolved.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(plain.errors.map { it.kind }).containsExactly("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
        }
    }

    @Test
    fun `a plugin that fails when the compiler first calls it is left out from then on, and accounts for any error`() {
        val later =
            plugin("later", "app.later", "storage.registerExtension(FirExtensionRegistrarAdapter.Companion, new Later());", FAILS_LATER)
        DetektBridge().use { bridge ->
            val first = bridge.analyze(request("later", UNRESOLVED, compiler(listOf(later))))
            val second = bridge.analyze(request("later", OPENED, compiler(listOf(later))))

            assertThat(first.errors).isEmpty()
            assertThat(first.issues.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(second.errors).isEmpty()
            assertThat(second.reused).isTrue()
        }
    }

    @Test
    fun `a plugin made for a compiler that bundles its libraries under its own package loads beside one that does not`() {
        val names =
            """
            Class<?> element = org.jetbrains.kotlin.com.intellij.psi.PsiElement.class;
            if (!element.getName().equals("com.intellij.psi.PsiElement")) {
                throw new IllegalStateException(element.getName());
            }
            """
        val bundling = plugin("bundling", "app.bundling", names)
        DetektBridge().use { bridge ->
            val reply = bridge.analyze(request("bundling", UNRESOLVED, compiler(listOf(bundling))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
        }
    }

    @Test
    fun `plugins whose jars are not all there are not loaded, and account for any error`() {
        DetektBridge().use { bridge ->
            val reply = bridge.analyze(request("gone", UNRESOLVED, compiler(listOf(directory.resolve("gone.jar").toString()), whole = false)))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.issues.map { it.rule }).contains("EmptyFunctionBlock")
        }
    }

    @Test
    fun `a failure that no plugin had a part in is the request's`() {
        val broken = Files.writeString(directory.resolve("baseline.xml"), "not a baseline").toString()
        DetektBridge().use { bridge ->
            val asked = request("fails", directory, jar, UNRESOLVED, baseline = broken, compiler = compiler(listOf(allOpen)))
            val failed = runCatching { bridge.analyze(asked) }

            assertThat(failed.isFailure).isTrue()
            assertThat(bridge.analyze(request("fails", UNRESOLVED, compiler(listOf(allOpen)))).errors).hasSize(1)
        }
    }
}
