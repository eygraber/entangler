/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.analyzer.detekt.tool

import com.intellij.mock.MockProject
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.toasttab.entangler.analyzer.api.tool.CompileError
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.shared.EventThread
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Place
import com.toasttab.entangler.analyzer.shared.Places
import com.toasttab.entangler.analyzer.shared.RebuiltJars
import com.toasttab.entangler.analyzer.shared.kotlinFile
import dev.detekt.api.Config
import dev.detekt.api.Issue
import dev.detekt.core.Analyzer
import dev.detekt.core.ProcessingSettings
import dev.detekt.core.RuleDescriptor
import dev.detekt.core.baseline.BaselineResultMapping
import dev.detekt.core.config.validation.checkConfiguration
import dev.detekt.core.getRules
import dev.detekt.core.rules.createRuleProviders
import dev.detekt.core.tooling.getDefaultConfiguration
import dev.detekt.core.tooling.loadConfiguration
import dev.detekt.core.util.PerformanceMonitor
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.tooling.api.spec.ProcessingSpec
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.components.collectDiagnostics
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.diagnostics.DiagnosticUtils.getLineAndColumnRangeInPsiFile
import org.jetbrains.kotlin.psi.KtFile
import java.io.Writer
import java.net.URLClassLoader
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs detekt's analyzer on in-memory files inside analysis sessions that stay alive between requests. Calls may overlap: a setup
 * without type resolution serves several requests at once, and requests for a setup with it take turns.
 *
 * A file that does not compile beside the other files it was given is tried again against the classpath alone, and that answer
 * stands when it compiles there: a function declared in one of those files and in the compiled classes is found twice.
 *
 * A request's environment names a setup: one configuration, plugin set and classpath. The first request for a setup loads the rules and builds
 * the compiler session; later ones add only their files on top. Rule execution, suppression, path filters and baseline matching are
 * detekt's own code.
 *
 * @param clock the time a setup is stamped with at each use
 */
class DetektTool internal constructor(
    clock: InstantSource
) : ToolHalf<DetektSettings>,
    AutoCloseable {
    /** The tool half as its class loader makes it, which tells how long a setup has gone unused by the system clock. */
    constructor() : this(InstantSource.system())

    private companion object {
        /** The rule jars every tool half of this class loader has loaded, by the name of their contents. */
        val pluginLoaders = ConcurrentHashMap<String, PluginLoader>()

        init {
            EventThread.retire()
        }
    }

    private val lightSlots = Places(clock, ::dispose)
    private val fullSlots = Places(clock, ::dispose)

    override fun trim(idle: Duration): Int =
        lightSlots.trim(idle) + fullSlots.trim(idle)

    override fun release(environments: List<String>): Int =
        lightSlots.release(environments) + fullSlots.release(environments)

    override fun count(): Int =
        (lightSlots.all() + fullSlots.all()).count { it.holds() }

    override fun close() {
        lightSlots.close()
        fullSlots.close()
    }

    override fun analyze(request: ToolRequest<DetektSettings>): ToolReply {
        val settings = request.settings
        val slots = if (settings.full) fullSlots else lightSlots
        val slot = slots.enter(request.environment) { Slot(request.environment) }
        val turn = slot.turn.takeIf { settings.full }
        turn?.lock()
        try {
            return try {
                answer(slot, request)
            } catch (failure: Throwable) {
                if (slot.unplugged || !settings.full || settings.compiler.plugins.isEmpty() || !settings.compiler.pluginsWhole) {
                    throw failure
                }
                unplugged(slot, request, failure)
            }
        } catch (failure: Throwable) {
            if (turn == null) {
                slots.drop(slot)
            } else {
                dispose(slot)
            }
            throw failure
        } finally {
            turn?.unlock()
            slots.leave(slot, request.limit)
        }
    }

    /**
     * The answer of the setup built again without compiler plugins, after a request failed with them: a plugin made for another
     * compiler can fail when the compiler calls it. The setup stays without them. When it fails without them too, they had no
     * part in the [failure], which is thrown.
     */
    private fun unplugged(slot: Slot, request: ToolRequest<DetektSettings>, failure: Throwable): ToolReply {
        dispose(slot)
        slot.unplugged = true
        try {
            return answer(slot, request)
        } catch (_: Throwable) {
            slot.unplugged = false
            throw failure
        }
    }

    /** What the slot's setup makes of the request. A request that builds the setup has it whole before a rebuilt jar is read again. */
    private fun answer(slot: Slot, request: ToolRequest<DetektSettings>): ToolReply =
        if (slot.holds()) reply(slot, request) else RebuiltJars.fresh(request.settings.classpath) { reply(slot, request) }

    private fun reply(slot: Slot, request: ToolRequest<DetektSettings>): ToolReply {
        val settings = request.settings
        val relPath = Path.of(request.checkout).relativize(Path.of(request.path)).toString()
        var reused = true
        val setup =
            slot.setup {
                reused = false
                create(request, !slot.unplugged)
            }
        val target = setup.file(relPath, request.content, settings.beside)
        val errors = mutableListOf<CompileError>()
        var issues = if (settings.full) typed(setup, target, errors, settings.errorsOnly) else setup.run(target)
        if (errors.isNotEmpty() && settings.beside.isNotEmpty()) {
            val alone = mutableListOf<CompileError>()
            val against = typed(setup, setup.file(relPath, request.content, emptyList()), alone, settings.errorsOnly)
            if (alone.isEmpty()) {
                errors.clear()
                issues = against
            }
        }
        val kept = settings.baseline?.let { BaselineResultMapping().filterByBaseline(Path.of(it), issues) } ?: issues
        val findings = kept.filter { it.severity.name == ERROR && it.suppressReasons.isEmpty() }.map { describe(it, request.path) }
        return ToolReply(ToolOutcome.TOLD, null, findings, errors, null, reused)
    }

    /**
     * Adds the syntax error or the compiler errors in [target] to [errors]. Only when there are none does it run the rules with type
     * resolution, because rules are not written for source that does not compile, and not when only the errors are asked for. An
     * error that may be there only because a compiler plugin did not load is no error of the source, as it is none to detekt's own
     * task, which loads no plugins and runs its rules whatever the compiler says.
     */
    private fun typed(setup: Setup, target: KtFile, errors: MutableList<CompileError>, errorsOnly: Boolean): List<Issue> {
        PsiTreeUtil.findChildOfType(target, PsiErrorElement::class.java)?.let {
            errors += error(it, it.errorDescription, CompileError.SYNTAX)
            return emptyList()
        }
        try {
            return analyze(target) {
                target
                    .collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS)
                    .filter {
                        it.severity == KaSeverity.ERROR &&
                            it.factoryName !in ONE_FILE_ERRORS &&
                            !setup.excuses(it.factoryName)
                    }
                    .forEach { errors += error(it.psi, it.defaultMessage, it.factoryName) }
                if (errors.isEmpty() && !errorsOnly) setup.run(target) else emptyList()
            }
        } finally {
            setup.forget()
        }
    }

    private fun error(element: PsiElement, message: String, kind: String): CompileError {
        val start = getLineAndColumnRangeInPsiFile(element.containingFile, element.textRange).start
        return CompileError(start.line, start.column, message, kind)
    }

    private fun create(request: ToolRequest<DetektSettings>, plugged: Boolean): Setup {
        val plugins = plugins(request.settings)
        try {
            return Setup(request.settings, request.checkout, plugins, plugged)
        } catch (failure: Throwable) {
            forget(plugins)
            throw failure
        }
    }

    private fun plugins(settings: DetektSettings): PluginLoader? {
        val jars = settings.plugins
        if (jars.isEmpty()) {
            return null
        }
        return pluginLoaders.compute(settings.pluginsName) { name, loader ->
            (
                loader ?: PluginLoader(
                    name,
                    URLClassLoader(
                        jars
                            .map {
                                Path.of(it).toUri().toURL()
                            }
                            .toTypedArray(),
                        javaClass.classLoader
                    )
                )
                )
                .also { it.users.incrementAndGet() }
        }
    }

    private fun dispose(slot: Slot) {
        val setup = slot.take() ?: return
        try {
            setup.close()
        } finally {
            forget(setup.plugins)
        }
    }

    private fun forget(plugins: PluginLoader?) {
        if (plugins == null) {
            return
        }
        var unused = false
        pluginLoaders.computeIfPresent(plugins.name) { _, loader ->
            unused = loader.users.decrementAndGet() == 0
            loader.takeUnless { unused }
        }
        if (unused) {
            plugins.loader.close()
        }
    }

    private fun describe(issue: Issue, file: String): ToolFinding =
        ToolFinding(issue.ruleInstance.id, issue.message, file, issue.location.source.line, issue.location.source.column, ERROR)
}

/** Rule jars loaded once and shared by every setup that names the same contents. [users] changes only inside the map's `compute` for [name]. */
private class PluginLoader(
    val name: String,
    val loader: URLClassLoader
) {
    val users = AtomicInteger()
}

/** Where one setup lives. The setup is guarded by this slot. */
private class Slot(
    key: String
) : Place(key) {
    /** Held by the one request that is using a setup with type resolution. */
    val turn = ReentrantLock(true)
    private val changing = ReentrantLock()
    private var setup: Setup? = null

    /** Whether a compiler plugin failed in this setup, which is built without them from then on. Read and set during a [turn]. */
    var unplugged = false

    fun setup(create: () -> Setup): Setup =
        changing.withLock { setup ?: create().also { setup = it } }

    fun take(): Setup? =
        changing.withLock { setup.also { setup = null } }

    fun holds(): Boolean =
        changing.withLock { setup != null }
}

@OptIn(KaPlatformInterface::class)
private class Setup(
    request: DetektSettings,
    checkout: String,
    val plugins: PluginLoader?,
    plugged: Boolean
) : AutoCloseable {
    private val base = Path.of(checkout)
    private val mode = if (request.full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule
    private val compilerPlugins: CompilerPlugins?

    init {
        val friends = request.friends
        val compiler = request.compiler
        val ruleLoader = plugins?.loader
        val spec =
            ProcessingSpec {
                logging {
                    outputChannel = Writer.nullWriter()
                    errorChannel = Writer.nullWriter()
                }
                project {
                    basePath = base
                    analysisMode = mode
                }
                config {
                    useDefaultConfig = request.buildUponDefaultConfig
                    configPaths = request.configs.map(Path::of)
                }
                extensions {
                    if (ruleLoader != null) {
                        fromClassloader { ruleLoader }
                    }
                }
                compiler {
                    request.jvmTarget?.let { jvmTarget = it }
                    languageVersion = compiler.languageVersion
                    apiVersion = compiler.apiVersion
                    classpath = request.classpath.map(Path::of)
                    freeCompilerArgs =
                        compiler.arguments + if (friends.isEmpty()) emptyList() else listOf("-Xfriend-paths=${friends.joinToString(",")}")
                }
            }
        val config = WORKAROUND_CONFIGURATION.invoke(null, spec, spec.loadConfiguration()) as Config
        settings = ProcessingSettings(spec, config, PerformanceMonitor())
        try {
            checkConfiguration(settings, spec.getDefaultConfiguration())
            rules = getRules(mode, settings.createRuleProviders(), settings.config, settings::debug).filter { it.ruleInstance.active }
            val environment = ENVIRONMENT.get(settings)
            module = environment.javaClass.getDeclaredField("sourceModule").apply { isAccessible = true }.get(environment) as KaSourceModule
            compilerPlugins =
                if (request.full && compiler.plugins.isNotEmpty()) {
                    val configuration = environment.javaClass.getDeclaredField("configuration").apply { isAccessible = true }.get(environment)
                    CompilerPlugins(
                        compiler.plugins,
                        compiler.pluginOptions,
                        configuration as CompilerConfiguration,
                        plugged && compiler.pluginsWhole
                    )
                } else {
                    null
                }
            compilerPlugins?.let { (module.project as MockProject).registerService(KotlinCompilerPluginsProvider::class.java, it) }
        } catch (failure: Throwable) {
            settings.close()
            throw failure
        }
    }

    /**
     * An in-memory file at [relPath] under the base path the setup was created with, which resolves against the files [beside]
     * it and then the setup's module.
     */
    fun file(relPath: String, content: String, beside: List<DetektSource>): KtFile =
        kotlinFile(module, base.resolve(relPath), content, beside.associate { base.resolve(it.relPath) to it.content })

    /** Lets go of the files of a finished request. Only for a setup that serves one request at a time. */
    fun forget() {
        Leftovers.clear(module.project)
    }

    fun run(file: KtFile): List<Issue> =
        Analyzer(settings, rules, emptyList(), mode).run(listOf(file))

    /** Whether a compiler error of this [kind] may be there only because a compiler plugin of the request is not loaded. */
    fun excuses(kind: String): Boolean =
        compilerPlugins?.excuses(kind) == true

    override fun close() {
        try {
            settings.close()
        } finally {
            compilerPlugins?.close()
        }
    }
}

private val WORKAROUND_CONFIGURATION =
    Class
        .forName("dev.detekt.core.tooling.ProcessingSpecSettingsBridgeKt")
        .getDeclaredMethod("workaroundConfiguration", ProcessingSpec::class.java, Config::class.java)
        .apply { isAccessible = true }

private val ENVIRONMENT =
    ProcessingSettings::class.java.getDeclaredField("environmentAware").apply { isAccessible = true }

/** Compiler errors caused by seeing one file beside its module's compiled classes, which say nothing about the file. */
private val ONE_FILE_ERRORS = setOf("SEALED_INHERITOR_IN_DIFFERENT_MODULE")

/** How detekt names the severity of an issue that fails a build. */
private const val ERROR = "Error"
