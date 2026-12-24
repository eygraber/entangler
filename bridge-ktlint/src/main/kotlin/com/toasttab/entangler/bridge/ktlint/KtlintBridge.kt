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
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Function

/**
 * Runs ktlint the way Spotless does: every rule set on the classpath, with the repository's `.editorconfig` as defaults. Calls may
 * overlap.
 *
 * Request keys: `content`, `path` (the file's real path), `editorConfig` (the `.editorconfig` path) and `settings` (a name for that
 * file's content). Reply keys: `clean` (formatting leaves the content as it is and reports no error) and `errors` (line, column,
 * rule and detail of each lint error in content that is not clean).
 */
public class KtlintBridge : Function<Map<String, Any?>, Map<String, Any?>> {
    private val providers: Set<RuleProvider> =
        ServiceLoader.load(RuleSetProviderV3::class.java, javaClass.classLoader).flatMap { it.getRuleProviders() }.toSet()
    private val engines = ConcurrentHashMap<String, KtLintRuleEngine>()

    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val content = request["content"] as String
        val engine = engine(Path.of(request["editorConfig"] as String), request["settings"] as String)
        val code = Code.fromSnippetWithPath(content, Path.of(request["path"] as String))
        if (formatsToItself(engine, code, content)) {
            return mapOf("clean" to true, "errors" to emptyList<List<String>>())
        }
        val errors = mutableListOf<List<String>>()
        engine.lint(code) { error ->
            errors += listOf(error.line.toString(), error.col.toString(), error.ruleId.value, error.detail.replace('\n', ' '))
        }
        return mapOf("clean" to false, "errors" to errors)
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

    /** The engine for one `.editorconfig` content. When a new content would exceed the limit, the engines for the others are dropped. */
    private fun engine(editorConfig: Path, settings: String): KtLintRuleEngine {
        engines[settings]?.let { return it }
        if (engines.size >= ENGINE_LIMIT) {
            engines.clear()
        }
        return engines.computeIfAbsent(settings) {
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
