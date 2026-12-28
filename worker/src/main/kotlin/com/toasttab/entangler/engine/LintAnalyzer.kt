package com.toasttab.entangler.engine

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.bridge.protocol.LintProtocol
import com.toasttab.entangler.bridge.protocol.LintRequest
import com.toasttab.entangler.bridge.protocol.LintSource
import com.toasttab.entangler.descendants
import com.toasttab.entangler.parseXml
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.CATALOG
import com.toasttab.entangler.workspace.KOTLIN
import com.toasttab.entangler.workspace.LINT
import com.toasttab.entangler.workspace.MAIN_SOURCES
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.PROJECT_SCRIPTS
import com.toasttab.entangler.workspace.SourceKind
import com.toasttab.entangler.workspace.isResource
import com.toasttab.entangler.workspace.readSource
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Android lint on one Kotlin file, one of a module's own Gradle scripts or one of its XML resource files, described as a
 * one-module project. A resource file is given with the other XML resource files of its source set and of the main one, so
 * that lint's checks across a module's resources run on all of them. Lint is told what it was given and leaves out the
 * checks that say they need more, such as the module's sources beside its resources. Its version, configuration, baseline and custom checks are the ones the module's build names. The module's lint options,
 * classpath and SDK come from the lint model the build wrote.
 *
 * It runs in a bridge loaded next to the lint jars that keeps the compiler environment for a classpath alive between requests.
 */
internal class LintAnalyzer(
    private val host: Host
) : Analyzer {
    override val id = LINT

    /**
     * What a run needs besides the content.
     *
     * @property config the build's lint configuration, relative to the checkout
     * @property around the other files of the checkout the run reads where they are, relative to it
     * @property beside the other resource files lint is given with a resource file, relative to the checkout
     * @property manifest the manifest lint is given as the module's merged one, or null for a module that has none
     * @property named the module's Kotlin files that a Kotlin file names, which lint reads as source with it
     * @property resources names what the module's resource directories hold, which lint looks resources up in for a Kotlin file
     */
    private class Inputs(
        val target: Target,
        val config: String?,
        val toolClasspath: List<Path>,
        val toolStamp: String,
        val checks: List<Path>,
        val baseline: Path?,
        val classpath: ModuleClasspath,
        val kind: Kind,
        val around: List<String>,
        val beside: List<String>,
        val manifest: LintManifest?,
        val named: List<LintSource>,
        val resources: String,
    )

    /**
     * What kind of file lint is run on. A Kotlin file is compiled against the module's classpath, and the classes a resource file
     * names are looked up in it.
     */
    private enum class Kind {
        KOTLIN,
        SCRIPT,
        RESOURCE,
    }

    /** One issue of a lint report, with [file] relative to the analyzed tree. */
    private class Issue(
        val id: String,
        val severity: String,
        val message: String,
        val file: String,
        val line: Int,
        val column: Int
    )

    /**
* What one lint run produced.
     *
     * @property issues what lint reported, or null when it wrote no report
     * @property cold whether the run built its compiler environment
     * @property mergedManifest whether a check read the module's merged manifest
     * @property gathered the issues whose checks gathered what they found across files
     * @property leftOut the issues it did not check because their checks list the module's files
     */
    private class Report(
        val exit: Int,
        val issues: List<Issue>?,
        val cold: Boolean,
        val mergedManifest: Boolean,
        val gathered: Set<String>,
        val leftOut: List<String>
    )

    private val loaders = Loaders(LintProtocol::class.java, "com.toasttab.entangler.bridge.lint.LintBridge")
    private val lintCache = host.home.cache.resolve("lint").createDirectories()
    private val emptyDirectory = host.home.scratch.resolve("empty").createDirectories()
    private val mergedFrom = ConcurrentHashMap<Path, String>()
    private val heldResources = Fresh<List<Path>, String>(FRESH)

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val kind =
            when {
                target.relPath.endsWith(KOTLIN) -> Kind.KOTLIN
                target.relPath.substringAfterLast('/') in PROJECT_SCRIPTS -> Kind.SCRIPT
                isResource(target.relPath) -> Kind.RESOURCE
                else -> return Plan.NotApplicable
            }
        val wiring = host.wirings.of(worktree)
        val owner = wiring.owner(target.relPath) ?: return Plan.NotApplicable
        if (kind == Kind.SCRIPT && owner.dir != target.relPath.substringBeforeLast('/', "")) {
            return Plan.NotApplicable
        }
        val lint = owner.lint ?: return Plan.NotApplicable
        if (lint.classpath.isEmpty()) {
            return Plan.Skip("tool", lint.unable?.let { "Gradle could not resolve lint's jars: $it" } ?: UNREPORTED)
        }
        val tool = host.jars(worktree, lint.classpath)
        tool.missing?.let { return Plan.Skip("tool", "$it is gone, a jar of lint: sync again") }
        val checks =
            lint.checks.map { check ->
                if (!check.endsWith(".jar")) {
                    return Plan.Skip("rules", "lint check $check is not one this tool fetches")
                }
                host.toolchain.built(worktree, check) ?: return Plan.Skip("rules", "no worktree has built $check")
            }
        val groovy = lint.groovy.map(Path::of).filter(disk::exists)
        val classpaths =
            if (kind == Kind.KOTLIN) {
                host.classpaths(target) { return it }.filter(::checked).ifEmpty { return Plan.NotApplicable }
            } else {
                listOf(uncompiled(target, owner.dir, groovy) { return it })
            }
        val baseline = lint.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { worktree.root.resolve(it) }
        val bridge = host.home.bridges.resolve("bridge-lint.jar")
        val toolClasspath = tool.files + groovy + listOf(bridge)
        val toolStamp = sha256("${tool.stamp}|${disk.stamp(listOf(bridge) + groovy)}")
        val beside = if (kind == Kind.RESOURCE) resourcesBeside(worktree.root, target.relPath) else emptyList()
        val around = directoryConfigs(target) + listOfNotNull(CATALOG.takeIf { kind == Kind.SCRIPT })
        val runs =
            classpaths.map { classpath ->
                val loaded = checks + classpath.checks
                val manifest = lintManifest(worktree.root, classpath, disk, mergedFrom)
                val named = if (kind == Kind.KOTLIN) named(target, classpath) else emptyList()
                val resources = if (kind == Kind.KOTLIN) held(classpath.facts.resources) else ""
                val inputs =
                    Inputs(
                        target,
                        lint.config,
                        toolClasspath,
                        toolStamp,
                        loaded,
                        baseline,
                        classpath,
                        kind,
                        around,
                        beside,
                        manifest,
                        named,
                        resources,
                    )
                val settings =
                    loaded + listOf(config, baseline) + (around + beside).map { worktree.root.resolve(it) } + manifest?.reads.orEmpty()
                val read = sha256(named.joinToString("|") { "${it.path}:${sha256(it.content)}" })
                val parts = listOf(toolStamp, disk.identity(settings), manifest?.unsure.orEmpty(), environment(inputs), read, resources)
                inputs to parts.joinToString("#")
            }
        val first = runs.first().first
        val kept = Plan.Session("$id:${environment(first)}", "$id:${first.classpath.origin}", runs.map { environment(it.first) })
        return Plan.Run(runs.joinToString("+") { it.second }, kept) { together(runs.map { analyze(it.first) }) }
    }

    /** The module's Kotlin files that the target names, up to [MAX_NAMED_SOURCES], each as it is on disk. */
    private fun named(target: Target, classpath: ModuleClasspath): List<LintSource> =
        named(target.worktree.root.resolve(target.relPath), target.content, classpath.sources) { host.disk.names(it, ::topLevelNames) }
            .take(MAX_NAMED_SOURCES)
            .mapNotNull { file -> readSource(file)?.let { LintSource(file.toString(), it) } }

    /** Whether the build's lint task looks at the sources [classpath] is of, which its lint options can have it leave out. */
    private fun checked(classpath: ModuleClasspath): Boolean =
        when {
            classpath.facts.kind == SourceKind.TEST_FIXTURES -> !classpath.lint.ignoreTestFixtures
            classpath.facts.kind.tests -> !classpath.lint.ignoreTestSources
            else -> true
        }

    /**
     * Names what the resource [directories] hold: every file by where it is in them, and every XML file by its content too.
     * Lint reads the values, ids and layouts of the XML files and takes the others by their names.
     */
    private fun held(directories: List<Path>): String =
        heldResources.get(directories) { roots ->
            val files =
                roots.flatMapIndexed { index, root ->
                    entries(root).flatMap { type -> entries(type).map { "$index/${type.name}/${it.name}" to it } }
                }.sortedBy { it.first }
            val contents = host.disk.identity(files.map { (_, file) -> file.takeIf { it.name.endsWith(XML) } })
            sha256(files.joinToString("|") { it.first } + "#" + contents)
        }

    /** What lint finds for every variant the file is linted for: each finding once, or the first run that did not come out whole. */
    private fun together(verdicts: List<Verdict>): Verdict =
        verdicts.firstOrNull { it.outcome != Outcome.OK }
            ?: Verdict(
                outcome = Outcome.OK,
                findings = verdicts.flatMap { it.findings }.distinct(),
                note = verdicts.firstNotNullOfOrNull { it.note },
                cold = verdicts.any { it.cold },
            )

    /**
     * The main sources' classpath of the [module] that a Gradle script or a resource file is in, for the lint options and the
     * kind of module it names. Lint reads a script's own lines and nothing the module compiles against.
     */
    private inline fun uncompiled(target: Target, module: String, groovy: List<Path>, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        if (module.isEmpty()) {
            otherwise(Plan.Skip("module", "the files of the root project are not ones lint is run on here"))
        }
        if (target.relPath.endsWith(GROOVY_SCRIPT) && groovy.isEmpty()) {
            otherwise(Plan.Skip("tool", "which Groovy the build runs on is not known until the build is synced again"))
        }
        return host.models.find(target.worktree, module, MAIN_SOURCES)
            ?: otherwise(Plan.Skip("classpath", "no worktree has built a lint model for $module"))
    }

    /** Names what a run's compiler environment is built from. A Gradle script's has no classpath. */
    private fun environment(inputs: Inputs): String =
        if (inputs.kind == Kind.SCRIPT) "${inputs.classpath.identity}:${inputs.kind}" else inputs.classpath.identity

    override fun trim(idle: Duration) {
        loaders.askCreated { it.trim(idle) }
        host.shadows.trim()
    }

    override fun release(environments: Collection<String>): Int {
        val closed = loaders.askCreated { it.release(environments.toList()) }.sum()
        environments.forEach(host.shadows::release)
        return closed
    }

    override fun kept(): String =
        "${loaders.askCreated { it.count() }.sum()} sessions"

    /** Every `lint.xml` that could apply to the target, from its directory up, whether or not it exists. */
    private fun directoryConfigs(target: Target): List<String> =
        generateSequence(target.relPath.substringBeforeLast('/', "")) {
            it.substringBeforeLast('/', "")
        }.takeWhile { it.isNotEmpty() }.map { "$it/lint.xml" }.toList()

    /**
     * What lint finds. A run in which lint reports an error of its own is a failure, because its findings may be incomplete.
     * A run in which a check read the merged manifest says nothing when the manifest it was given may not be the one a build
     * would merge. What a check gathers across files to judge an application by is left out: here it gathered from one file.
     */
    private fun analyze(inputs: Inputs): Verdict {
        val report = run(inputs)
        val issues = report.issues ?: return Verdict(Outcome.FAILED, emptyList(), "lint exit ${report.exit} without a report")
        issues.firstOrNull { it.id == INTERNAL_ERROR }?.let {
            return Verdict(Outcome.FAILED, emptyList(), it.message.take(NOTE_LENGTH), report.cold)
        }
        val unsure = inputs.manifest?.unsure
        if (report.mergedManifest && unsure != null) {
            return Verdict(Outcome.DEGRADED, emptyList(), "a check reads the merged manifest, and $unsure", report.cold)
        }
        // A finding at no line comes from a check that looks across the project's files, and here it sees only this one.
        val findings =
            issues.filter {
                it.id !in ABOUT_THE_RUN && it.id !in report.gathered && (it.severity == "Error" || it.severity == "Fatal") &&
                    it.file.endsWith(inputs.target.relPath) && it.line > 0 && !beyond(inputs, it)
            }
                .map { Finding(id, it.id, it.message, it.line, it.column) }
        val note = report.leftOut.takeIf { it.isNotEmpty() }?.let { "$LEFT_OUT ${it.joinToString(", ")}" }
        return Verdict(Outcome.OK, findings, note, report.cold)
    }

    /**
     * Whether [issue], found in a resource file, says a class is missing that the module's sources declare and the build has yet
     * to compile. Lint looks a class up among the compiled ones, and is given none of the module's sources with a resource file.
     */
    private fun beyond(inputs: Inputs, issue: Issue): Boolean {
        if (inputs.kind != Kind.RESOURCE) {
            return false
        }
        val module = inputs.target.worktree.root.resolve(inputs.classpath.module)
        return issue.id == MISSING_CLASS && declaredInSources(module, issue.message, host.disk::exists)
    }

    /** Runs lint in the tree kept for the classpath, which one run holds at a time, as it does the classpath's compiler environment. */
    private fun run(inputs: Inputs): Report =
        host.shadows.kept(environment(inputs), inputs.target.relPath, inputs.target.content) { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.worktree.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            inputs.around.forEach { shadow.mirror(root.resolve(it), it) }
            val beside = inputs.beside.mapNotNull { shadow.mirror(root.resolve(it), it) }
            if (inputs.kind == Kind.RESOURCE) {
                resourceRoots(target.relPath).forEach { shadow.keep(it, inputs.beside) }
            }
            val report = shadow.root.resolve("lint-report.xml")
            report.deleteIfExists()
            val manifest = inputs.manifest?.let { shadow.write("${classpath.module}/AndroidManifest.xml", it.text) }
            val descriptor = shadow.write("lint-project.xml", descriptor(shadow, inputs, manifest, beside))
            val args = mutableListOf("--project", descriptor.toString(), "--xml", report.toString())
            args += listOf("--quiet", "--offline", "--nolines", "--exitcode", "--fullpath", "--cache-dir", lintCache.toString())
            if (config != null) {
                args += listOf("--config", config.toString())
            }
            if (inputs.baseline != null) {
                args += listOf("--baseline", host.baselines.lint(inputs.baseline, target.relPath).toString())
            }
            val options = classpath.lint
            val disabled = options.disabled + options.severities.filterValues { it == "IGNORE" }.keys
            if (disabled.isNotEmpty()) {
                args += listOf("--disable", disabled.distinct().joinToString(","))
            }
            for ((flag, severity) in SEVERITY_FLAGS) {
                val ids = options.severities.filterValues { it == severity }.keys
                if (ids.isNotEmpty()) {
                    args += listOf(flag, ids.joinToString(","))
                }
            }
            if (options.warningsAsErrors) {
                args += "-Werror"
            }
            val request =
                LintRequest(
                    args = args,
                    environment = environment(inputs),
                    limit = host.settings.sessionLimit,
                    empty = emptyDirectory.toString(),
                    path = shadow.file.toString(),
                    content = target.content,
                    beside = inputs.named,
                    checkTestSources = options.checkTestSources,
                    everyResource = inputs.kind == Kind.RESOURCE,
                    mergedManifest = inputs.manifest?.unsure == null,
                    sourceSet = if (inputs.kind == Kind.KOTLIN) classpath.facts.kind.name else "",
                    resources = if (inputs.kind == Kind.KOTLIN) classpath.facts.resources.map { it.toString() } else emptyList(),
                    resourcesStamp = inputs.resources,
                    backported = classpath.facts.backported.map { it.toString() },
                )
            val reply = loaders.ask(inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) }
            Report(
                reply.exit,
                if (report.exists()) issues(report, shadow) else null,
                !reply.reused,
                reply.mergedManifest,
                reply.gathered.toSet(),
                reply.leftOut
            )
        }

    private fun issues(report: Path, shadow: Shadow): List<Issue> {
        val prefix = "${shadow.root}/"
        return parseXml(report).descendants("issue").map { issue ->
            val location = issue.descendants("location").firstOrNull()
            Issue(
                id = issue.getAttribute("id"),
                severity = issue.getAttribute("severity"),
                message = issue.getAttribute("message"),
                file = location?.getAttribute("file").orEmpty().removePrefix(prefix),
                line = location?.getAttribute("line")?.toIntOrNull() ?: 0,
                column = location?.getAttribute("column")?.toIntOrNull() ?: 0,
            )
        }
    }

    private fun descriptor(shadow: Shadow, inputs: Inputs, manifest: Path?, beside: List<Path>): String =
        buildString {
            val classpath = inputs.classpath
            val compiled = inputs.kind == Kind.KOTLIN
            val resolved = inputs.kind != Kind.SCRIPT
            append("<project incomplete=\"true\">\n")
            append("<root dir=\"${escape(shadow.root.toString())}\"/>\n")
            classpath.boot.firstOrNull {
                it.fileName.toString() == "android.jar"
            }?.parent?.parent?.parent?.let { append("<sdk dir=\"${escape(it.toString())}\"/>\n") }
            append(
                "<module name=\"${escape(classpath.module)}\" android=\"${classpath.android}\" library=\"${classpath.library}\"" +
                    " compute_source_roots=\"false\""
            )
            if (classpath.compileTarget.isNotEmpty()) {
                append(" compile-sdk-version=\"${escape(classpath.compileTarget)}\"")
            }
            classpath.facts.desugaring?.let { append(" desugar=\"${escape(it)}\"") }
            if (inputs.kind == Kind.RESOURCE) {
                (listOf(shadow.file) + beside).forEach { append(">\n<resource file=\"${escape(it.toString())}\"/") }
                append(">\n")
            } else {
                append(">\n<src file=\"${escape(shadow.file.toString())}\"")
                if (classpath.test && compiled) {
                    append(" test=\"true\"")
                }
                append("/>\n")
            }
            if (manifest != null) {
                append("<manifest file=\"${escape(manifest.toString())}\"/>\n")
                append("<merged-manifest file=\"${escape(manifest.toString())}\"/>\n")
            }
            if (resolved) {
                classpath.entries.forEach { append("<classpath jar=\"${escape(it.toString())}\"/>\n") }
            }
            if (compiled) {
                classpath.facts.annotations.forEach { append("<annotations file=\"${escape(it.toString())}\"/>\n") }
            }
            inputs.checks.forEach { append("<lint-checks jar=\"${escape(it.toString())}\"/>\n") }
            append("</module>\n</project>\n")
        }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
}

/**
 * The files that hold the same resources as the resource file at [relPath] under [root] for other configurations, such as the
 * translations of a values file or a layout's landscape form: those of its name in the other directories of its resource type
 * beside its own, of which [exists] says whether a file is there. Lint compares them with it.
 */
internal fun configurations(root: Path, relPath: String, exists: (Path) -> Boolean): List<String> {
    val directory = relPath.substringBeforeLast('/')
    val resources = directory.substringBeforeLast('/')
    val type = directory.substringAfterLast('/').substringBefore('-')
    val name = relPath.substringAfterLast('/')
    return runCatching { root.resolve(resources).listDirectoryEntries("{$type,$type-*}") }.getOrDefault(emptyList())
        .map { "$resources/${it.fileName}/$name" }
        .filter { it != relPath && exists(root.resolve(it)) }
        .sorted()
}

/** The resource directories lint is given with the resource file at [relPath]: its source set's and the main source set's. */
internal fun resourceRoots(relPath: String): List<String> {
    val own = relPath.substringBeforeLast('/').substringBeforeLast('/')
    return listOf(own, "${own.substringBeforeLast('/').substringBeforeLast('/')}/main/res").distinct()
}

/**
 * The other XML resource files under [root] that lint is given with the resource file at [relPath]: those of its
 * [resourceRoots], which hold the ids, layouts and values its checks across a module's resources look up.
 */
internal fun resourcesBeside(root: Path, relPath: String): List<String> =
    resourceRoots(relPath).flatMap { resources ->
        entries(root.resolve(resources)).flatMap { type ->
            entries(type).filter { it.name.endsWith(XML) }.map { "$resources/${type.name}/${it.name}" }
        }
    }.filter { it != relPath }.sorted()

private fun entries(directory: Path): List<Path> =
    runCatching { directory.listDirectoryEntries() }.getOrDefault(emptyList())

/**
 * Whether a source file of the module at [module] is named after the class that [message] says is missing, of which [exists]
 * says whether a file is there. Lint looks a class up among the compiled ones, where one the build has yet to compile is not.
 */
internal fun declaredInSources(module: Path, message: String, exists: (Path) -> Boolean): Boolean {
    val parts = CLASS_NAME.find(message)?.groupValues?.get(1)?.split('.', '$').orEmpty()
    val packages = parts.takeWhile { it.firstOrNull()?.isLowerCase() == true }
    val outer = parts.getOrNull(packages.size) ?: return false
    val file = (packages + outer).joinToString("/")
    return runCatching { module.resolve("src").listDirectoryEntries() }.getOrDefault(emptyList()).any { sourceSet ->
        SOURCE_DIRECTORIES.any { directory -> SOURCE_KINDS.any { exists(sourceSet.resolve("$directory/$file$it")) } }
    }
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val INTERNAL_ERROR = "LintError"
private const val LEFT_OUT = "not checked, because they list the module's files:"
private const val GROOVY_SCRIPT = ".gradle"
private const val XML = ".xml"
private const val UNREPORTED = "the build was synced before a sync reported lint's jars: sync again"

/** Issues lint raises about the baseline and the checks it loaded, not about the file. */
private val ABOUT_THE_RUN = setOf("LintBaseline", "LintBaselineFixed", "ObsoleteLintCustomCheck")

/**
 * The one issue told from here by name. Lint declares that it can be told from a resource file alone, and looks the class up
 * among the module's compiled ones. Giving lint the module's sources instead would index them in the compiler environment kept
 * for the classpath, which every file of the module shares.
 */
private const val MISSING_CLASS = "MissingClass"
private val CLASS_NAME = Regex("`([\\w.$]+)`")
private val SOURCE_DIRECTORIES = listOf("java", "kotlin")
private val SOURCE_KINDS = listOf(KOTLIN, ".java")
