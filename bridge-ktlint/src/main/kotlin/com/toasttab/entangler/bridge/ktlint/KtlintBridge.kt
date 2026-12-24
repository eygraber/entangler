package com.toasttab.entangler.bridge.ktlint

import com.pinterest.ktlint.cli.ruleset.core.api.RuleSetProviderV3
import com.pinterest.ktlint.rule.engine.api.Code
import com.pinterest.ktlint.rule.engine.api.EditorConfigDefaults
import com.pinterest.ktlint.rule.engine.api.EditorConfigOverride
import com.pinterest.ktlint.rule.engine.api.KtLintRuleEngine
import com.pinterest.ktlint.rule.engine.core.api.AutocorrectDecision
import com.pinterest.ktlint.rule.engine.core.api.RuleProvider
import com.pinterest.ktlint.rule.engine.core.api.propertyTypes
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.function.Function

/**
 * Runs ktlint the way Spotless does: every rule set on the classpath, with the repository's `.editorconfig` as defaults. Calls may
 * overlap.
 *
 * Input: file content, the file's real path, the `.editorconfig` path, and a name for that file's content. Output: `clean` or
 * `dirty` (whether formatting would change the content or leave an error), then one `line<TAB>column<TAB>rule<TAB>detail` entry per
 * lint error.
 */
public class KtlintBridge : Function<Array<String>, Array<String>> {
    private val providers: Set<RuleProvider> =
        ServiceLoader.load(RuleSetProviderV3::class.java, javaClass.classLoader).flatMap { it.getRuleProviders() }.toSet()
    private val engines =
        object : LinkedHashMap<String, KtLintRuleEngine>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KtLintRuleEngine>): Boolean =
                size > ENGINE_LIMIT
        }

    override fun apply(input: Array<String>): Array<String> {
        val (content, path, editorConfig, settings) = input
        val engine = engine(Path.of(editorConfig), settings)
        val code = Code.fromSnippetWithPath(content, Path.of(path))
        if (formatsToItself(engine, code, content)) {
            return arrayOf("clean")
        }
        val errors = ArrayList<String>()
        engine.lint(code) { error ->
            errors += "${error.line}\t${error.col}\t${error.ruleId.value}\t${error.detail.replace('\n', ' ')}"
        }
        return (listOf("dirty") + errors).toTypedArray()
    }

    /** One formatting pass, which is what Spotless runs. It stops at the first error, because a file with one is not clean. */
    private fun formatsToItself(engine: KtLintRuleEngine, code: Code, content: String): Boolean {
        var failed = false
        val formatted =
            try {
                engine.format(code, true, true) {
                    failed = true
                    throw FirstError()
                }
            } catch (failure: Exception) {
                if (!failed) {
                    throw failure
                }
                return false
            }
        return formatted == content
    }

    private fun engine(editorConfig: Path, settings: String): KtLintRuleEngine =
        synchronized(engines) {
            engines.getOrPut(settings) {
                val defaults =
                    if (Files.exists(editorConfig)) {
                        EditorConfigDefaults.load(editorConfig, providers.propertyTypes())
                    } else {
                        EditorConfigDefaults.EMPTY_EDITOR_CONFIG_DEFAULTS
                    }
                KtLintRuleEngine(providers, defaults, EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE, true, editorConfig.fileSystem)
            }
        }
}

private class FirstError : RuntimeException() {
    override fun fillInStackTrace(): Throwable =
        this
}

private const val ENGINE_LIMIT = 4
