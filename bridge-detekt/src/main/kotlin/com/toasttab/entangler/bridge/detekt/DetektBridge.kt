package com.toasttab.entangler.bridge.detekt

import com.intellij.openapi.util.text.StringUtilRt
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.impl.PsiFileFactoryImpl
import com.intellij.testFramework.LightVirtualFile
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Leftovers
import com.toasttab.entangler.bridge.Place
import com.toasttab.entangler.bridge.Places
import dev.detekt.api.Config
import dev.detekt.api.Issue
import dev.detekt.api.Severity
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
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.components.collectDiagnostics
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaDanglingFileModuleImpl
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileResolutionMode
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.diagnostics.DiagnosticUtils.getLineAndColumnRangeInPsiFile
import org.jetbrains.kotlin.idea.KotlinFileType
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.psi.KtFile
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.function.Function
import kotlin.concurrent.withLock

/**
 * Runs detekt's analyzer on in-memory files inside analysis sessions that stay alive between requests. Calls may overlap: setups
 * without type resolution serve several requests at once, and the caller sends one request at a time to a setup with it.
 *
 * A request names a setup: one configuration, plugin set and classpath. The first request for a setup loads the rules and builds
 * the compiler session; later ones add only their files on top. Rule execution, suppression, path filters and baseline matching are
 * detekt's own code.
 *
 * Request keys: `setup`, `limit` (setups of this kind to keep), `full`, `basePath`, `configs`, `buildUponDefaultConfig`, `plugins`
 * (rule jars), `pluginsName` (names their contents), `classpath`, `friends`, `jvmTarget`, `relPath`, `content`, `context` (pairs of
 * relative path and content that the file may refer to), `baseline` and `errors` (`always` to look for compiler errors on every
 * request with type resolution, instead of only when a rule reports an error).
 * Reply keys: `issues` (rule, message, line, column, severity, suppressed), `errors` (line, column, message for each compiler error
 * in the file, or null when it did not look) and `reused` (an earlier request built the setup).
 *
 * A request with `command` set to `trim` closes the setups of one kind (`full`) unused for `idleMillis`, then the least recently
 * used beyond `keep`. With `count` it reports how many setups of that kind are alive.
 */
class DetektBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val lightSlots = Places(System::nanoTime, ::dispose)
    private val fullSlots = Places(System::nanoTime, ::dispose)
    private val pluginLoaders = ConcurrentHashMap<String, PluginLoader>()

    init {
        EventThread.retire()
    }

    override fun apply(request: Map<String, Any?>): Map<String, Any?> =
        when (request["command"]) {
            "trim" -> mapOf("closed" to slots(request).trim(request["idleMillis"] as Long, request["keep"] as Int))
            "count" -> mapOf("count" to slots(request).all().size)
            else -> analyze(request)
        }

    override fun close() {
        lightSlots.close()
        fullSlots.close()
    }

    private fun slots(request: Map<String, Any?>): Places<Slot> =
        if (request["full"] == true) fullSlots else lightSlots

    private fun analyze(request: Map<String, Any?>): Map<String, Any?> {
        val slots = slots(request)
        val slot = slots.enter(request.text("setup")) { Slot(request.text("setup")) }
        var full: Setup? = null
        try {
            var reused = true
            val setup =
                slot.setup {
                    reused = false
                    create(request)
                }
            val target = setup.file(request.text("relPath"), request.text("content"))
            val context = request.pairs("context").map { (relPath, content) -> setup.file(relPath, content) }
            setup.join(listOf(target) + context)
            full = setup.takeIf { it.full }
            val checked = if (setup.full) typed(setup, target, request) else Checked(unbaselined(setup.run(target), request), null)
            return mapOf("issues" to checked.issues.map(::describe), "errors" to checked.errors, "reused" to reused)
        } catch (failure: Throwable) {
            slots.drop(slot)
            throw failure
        } finally {
            full?.forget()
            slots.leave(slot, (request["limit"] as? Int) ?: DEFAULT_LIMIT)
        }
    }

    /**
     * Runs the rules with type resolution. It looks for compiler errors in [target] when the request's `errors` is `always`, or when
     * a rule reports an error that is neither suppressed nor in the baseline, because only then does anyone act on the result.
     */
    private fun typed(setup: Setup, target: KtFile, request: Map<String, Any?>): Checked =
        analyze(target) {
            val issues = unbaselined(setup.run(target), request)
            val errors =
                if (request["errors"] == "always" || issues.any { it.severity == Severity.Error && it.suppressReasons.isEmpty() }) {
                    target.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).filter { it.severity == KaSeverity.ERROR && it.factoryName !in ONE_FILE_ERRORS }.map { diagnostic ->
                        val start = getLineAndColumnRangeInPsiFile(diagnostic.psi.containingFile, diagnostic.psi.textRange).start
                        listOf(start.line.toString(), start.column.toString(), diagnostic.defaultMessage)
                    }
                } else {
                    null
                }
            Checked(issues, errors)
        }

    private fun unbaselined(issues: List<Issue>, request: Map<String, Any?>): List<Issue> =
        request["baseline"]?.let { BaselineResultMapping().filterByBaseline(Path.of(it.toString()), issues) } ?: issues

    private fun create(request: Map<String, Any?>): Setup {
        val plugins = plugins(request)
        try {
            return Setup(request, plugins)
        } catch (failure: Throwable) {
            forget(plugins)
            throw failure
        }
    }

    private fun plugins(request: Map<String, Any?>): PluginLoader? {
        val jars = request.texts("plugins")
        if (jars.isEmpty()) {
            return null
        }
        return pluginLoaders.compute(request.text("pluginsName")) { name, loader ->
            (loader ?: PluginLoader(name, URLClassLoader(jars.map { Path.of(it).toUri().toURL() }.toTypedArray(), javaClass.classLoader))).also { it.users.incrementAndGet() }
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

    private fun describe(issue: Issue): List<String> =
        listOf(
            issue.ruleInstance.id,
            issue.message,
            issue.location.source.line.toString(),
            issue.location.source.column.toString(),
            issue.severity.name,
            issue.suppressReasons.isNotEmpty().toString(),
        )
}

/** Rule jars loaded once and shared by every setup that names the same contents. [users] changes only inside the map's `compute` for [name]. */
private class PluginLoader(val name: String, val loader: URLClassLoader) {
    val users = AtomicInteger()
}

/** What one run found. [errors] are the file's compiler errors as line, column and message, or null when it did not look for them. */
private class Checked(val issues: List<Issue>, val errors: List<List<String>>?)

/** Where one setup lives. The setup is guarded by this slot. */
private class Slot(key: String) : Place(key) {
    private val changing = ReentrantLock()
    private var setup: Setup? = null

    fun setup(create: () -> Setup): Setup =
        changing.withLock { setup ?: create().also { setup = it } }

    fun take(): Setup? =
        changing.withLock { setup.also { setup = null } }
}

private class Setup(request: Map<String, Any?>, val plugins: PluginLoader?) : AutoCloseable {
    val full = request["full"] == true
    private val base = Path.of(request.text("basePath"))
    private val mode = if (full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule

    init {
        val friends = request.texts("friends")
        val ruleLoader = plugins?.loader
        val spec =
            ProcessingSpec {
                logging {
                    outputChannel = Discard
                    errorChannel = Discard
                }
                project {
                    basePath = base
                    analysisMode = mode
                }
                config {
                    useDefaultConfig = request["buildUponDefaultConfig"] == true
                    configPaths = request.texts("configs").map(Path::of)
                }
                extensions {
                    if (ruleLoader != null) {
                        fromClassloader { ruleLoader }
                    }
                }
                compiler {
                    jvmTarget = request.text("jvmTarget")
                    classpath = request.texts("classpath").map(Path::of)
                    freeCompilerArgs = if (friends.isEmpty()) emptyList() else listOf("-Xfriend-paths=${friends.joinToString(",")}")
                }
            }
        val config = WORKAROUND_CONFIGURATION.invoke(null, spec, spec.loadConfiguration()) as Config
        settings = ProcessingSettings(spec, config, PerformanceMonitor())
        try {
            checkConfiguration(settings, spec.getDefaultConfiguration())
            rules = getRules(mode, settings.createRuleProviders(), settings.config, settings::debug).filter { it.ruleInstance.active }
            val environment = ENVIRONMENT.get(settings)
            module = environment.javaClass.getDeclaredField("sourceModule").apply { isAccessible = true }.get(environment) as KaSourceModule
        } catch (failure: Throwable) {
            settings.close()
            throw failure
        }
    }

    /** An in-memory file at [relPath] under the base path the setup was created with. */
    fun file(relPath: String, content: String): KtFile {
        val virtualFile = PathedFile(base.resolve(relPath), StringUtilRt.convertLineSeparators(content))
        val factory = PsiFileFactory.getInstance(module.project) as PsiFileFactoryImpl
        return factory.trySetupPsiForFile(virtualFile, KotlinLanguage.INSTANCE, true, false) as KtFile
    }

    @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
    fun join(files: List<KtFile>) {
        val dangling = KaDanglingFileModuleImpl(files, module, KaDanglingFileResolutionMode.PREFER_SELF)
        files.forEach { it.explicitModule = dangling }
    }

    /** Lets go of the files of a finished request. Only for a setup that serves one request at a time. */
    fun forget() {
        Leftovers.clear(module.project)
    }

    fun run(file: KtFile): List<Issue> =
        Analyzer(settings, rules, emptyList(), mode).run(listOf(file))

    override fun close() {
        settings.close()
    }
}

/** An in-memory file that reports the path the content belongs at, so path filters, baselines and rules see the real location. */
private class PathedFile(private val real: Path, text: String) : LightVirtualFile(real.fileName.toString(), KotlinFileType.INSTANCE, text) {
    override fun getPath(): String =
        real.toString()
}

private object Discard : Appendable {
    override fun append(text: CharSequence?): Appendable =
        this

    override fun append(text: CharSequence?, start: Int, end: Int): Appendable =
        this

    override fun append(character: Char): Appendable =
        this
}

private fun Map<String, Any?>.text(key: String): String =
    this[key] as String

private fun Map<String, Any?>.texts(key: String): List<String> =
    (this[key] as? List<*>).orEmpty().map { it as String }

private fun Map<String, Any?>.pairs(key: String): List<Pair<String, String>> =
    (this[key] as? List<*>).orEmpty().map { (it as List<*>).let { pair -> pair[0] as String to pair[1] as String } }

private val WORKAROUND_CONFIGURATION =
    Class.forName("dev.detekt.core.tooling.ProcessingSpecSettingsBridgeKt")
        .getDeclaredMethod("workaroundConfiguration", ProcessingSpec::class.java, Config::class.java)
        .apply { isAccessible = true }

private val ENVIRONMENT =
    ProcessingSettings::class.java.getDeclaredField("environmentAware").apply { isAccessible = true }

private const val DEFAULT_LIMIT = 4

/** Compiler errors caused by seeing one file beside its module's compiled classes, which say nothing about the file. */
private val ONE_FILE_ERRORS = setOf("SEALED_INHERITOR_IN_DIFFERENT_MODULE")
