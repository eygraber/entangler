package com.toasttab.entangler.bridge.ktlint

import com.pinterest.ktlint.cli.ruleset.core.api.RuleSetProviderV3
import com.pinterest.ktlint.rule.engine.api.Code
import com.pinterest.ktlint.rule.engine.api.EditorConfigDefaults
import com.pinterest.ktlint.rule.engine.api.EditorConfigOverride
import com.pinterest.ktlint.rule.engine.api.KtLintRuleEngine
import com.pinterest.ktlint.rule.engine.api.LintError
import com.pinterest.ktlint.rule.engine.core.api.AutocorrectDecision
import com.pinterest.ktlint.rule.engine.core.api.RuleId
import com.pinterest.ktlint.rule.engine.core.api.RuleProvider
import com.pinterest.ktlint.rule.engine.core.api.RuleSetId
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.CODE_STYLE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.END_OF_LINE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.EXPERIMENTAL_RULES_EXECUTION_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.EditorConfigProperty
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.INDENT_SIZE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.INDENT_STYLE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.INSERT_FINAL_NEWLINE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.MAX_LINE_LENGTH_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.RuleExecution
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.createRuleExecutionEditorConfigProperty
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.createRuleSetExecutionEditorConfigProperty
import com.pinterest.ktlint.rule.engine.core.api.propertyTypes
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Function

/**
 * Runs ktlint the way Spotless does: every rule set on the classpath, with the repository's `.editorconfig` as defaults and the
 * properties the build sets on top of it. Calls may overlap.
 *
 * Request keys: `content`, `path` (the file's real path), `editorConfig` (the `.editorconfig` path), `overrides` (the build's
 * properties by name, each value as text or null) and `settings` (a name for the `.editorconfig` content and the overrides).
 * Reply keys: `clean` (formatting leaves the content as it is and reports no error) and `errors` (line, column, rule and detail
 * of each lint error in content that is not clean).
 *
 * With `format` set, the reply is `formatted` (the content as Spotless would rewrite it) and `errors` (the errors formatting
 * cannot correct, which make Spotless fail instead of rewriting the file, each once and at its place in `formatted`).
 */
public class KtlintBridge : Function<Map<String, Any?>, Map<String, Any?>> {
    private val providers: Set<RuleProvider> =
        ServiceLoader.load(RuleSetProviderV3::class.java, javaClass.classLoader).flatMap { it.getRuleProviders() }.toSet()
    private val engines = ConcurrentHashMap<String, KtLintRuleEngine>()

    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val content = request["content"] as String
        val overrides = (request["overrides"] as? Map<*, *>).orEmpty().entries.associate { (name, value) -> name as String to value as String? }
        val engine = engine(Path.of(request["editorConfig"] as String), overrides, request["settings"] as String)
        val path = Path.of(request["path"] as String)
        val code = Code.fromSnippetWithPath(content, path)
        if (request["format"] == true) {
            return format(engine, code, path)
        }
        if (formatsToItself(engine, code, content)) {
            return mapOf("clean" to true, "errors" to emptyList<List<String>>())
        }
        val errors = mutableListOf<List<String>>()
        engine.lint(code) { errors += described(it) }
        return mapOf("clean" to false, "errors" to errors)
    }

    private fun described(error: LintError): List<String> =
        listOf(error.line.toString(), error.col.toString(), error.ruleId.value, error.detail.replace('\n', ' '))

    /**
     * ktlint reports an error once for each of its passes, at the place it had during that pass. So what the passes left is read
     * from the formatted content, where each error is once and at its final place.
     */
    private fun format(engine: KtLintRuleEngine, code: Code, path: Path): Map<String, Any?> {
        val during = mutableListOf<List<String>>()
        val formatted =
            engine.format(code, true, true) { error ->
                if (!error.canBeAutoCorrected) {
                    during += described(error)
                }
                AutocorrectDecision.ALLOW_AUTOCORRECT
            }
        if (during.isEmpty()) {
            return mapOf("formatted" to formatted, "errors" to during)
        }
        val left = mutableListOf<List<String>>()
        engine.lint(Code.fromSnippetWithPath(formatted, path)) { error ->
            if (!error.canBeAutoCorrected) {
                left += described(error)
            }
        }
        return mapOf("formatted" to formatted, "errors" to left.ifEmpty { during.distinct() })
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

    /** The engine for one set of settings. When a new set would exceed the limit, the engines for the others are dropped. */
    private fun engine(editorConfig: Path, overrides: Map<String, String?>, settings: String): KtLintRuleEngine {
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
            KtLintRuleEngine(providers, defaults, overriding(defaults, overrides), true, editorConfig.fileSystem)
        }
    }

    /**
     * [overrides] as Spotless hands them to ktlint. A name is a property of a rule on the classpath, one of the properties every
     * file has, or `ktlint_<rule set>` or `ktlint_<rule set>_<rule>` for whether those run. Other names are dropped. With any
     * override, the code style is `intellij_idea` unless the `.editorconfig` or an override sets it.
     */
    private fun overriding(defaults: EditorConfigDefaults, overrides: Map<String, String?>): EditorConfigOverride {
        if (overrides.isEmpty()) {
            return EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE
        }
        val known = (providers.flatMap { it.createNewRuleInstance().usesEditorConfigProperties } + EVERY_FILE).associateBy { it.name }
        val styled = CODE_STYLE in overrides || defaults.value.sections.any { CODE_STYLE in it.properties }
        val all = if (styled) overrides else overrides + (CODE_STYLE to SPOTLESS_CODE_STYLE)
        val properties = all.mapNotNull { (name, value) -> (known[name] ?: execution(name))?.let { it to value } }
        return if (properties.isEmpty()) {
            EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE
        } else {
            EditorConfigOverride.from(
                *properties.toTypedArray()
            )
        }
    }

    private fun execution(name: String): EditorConfigProperty<*>? {
        if (!name.startsWith(EXECUTION_PREFIX)) {
            return null
        }
        val parts = name.removePrefix(EXECUTION_PREFIX).split('_', limit = 2)
        return if (parts.size == 1) {
            RuleSetId(parts[0]).createRuleSetExecutionEditorConfigProperty(RuleExecution.enabled)
        } else {
            RuleId("${parts[0]}:${parts[1]}").createRuleExecutionEditorConfigProperty(RuleExecution.enabled)
        }
    }
}

private class FirstError : RuntimeException() {
    override fun fillInStackTrace(): Throwable =
        this
}

private const val ENGINE_LIMIT = 4
private const val CODE_STYLE = "ktlint_code_style"
private const val SPOTLESS_CODE_STYLE = "intellij_idea"
private const val EXECUTION_PREFIX = "ktlint_"
private val EVERY_FILE: List<EditorConfigProperty<*>> =
    listOf(
        CODE_STYLE_PROPERTY,
        END_OF_LINE_PROPERTY,
        INDENT_SIZE_PROPERTY,
        INDENT_STYLE_PROPERTY,
        INSERT_FINAL_NEWLINE_PROPERTY,
        MAX_LINE_LENGTH_PROPERTY,
        EXPERIMENTAL_RULES_EXECUTION_PROPERTY,
    )
