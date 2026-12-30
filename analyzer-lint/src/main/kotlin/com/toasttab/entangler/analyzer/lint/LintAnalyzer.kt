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

package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.KeptTree
import com.toasttab.entangler.analyzer.api.MAIN_SOURCES
import com.toasttab.entangler.analyzer.api.MAX_NAMED_SOURCES
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.NOTE_LENGTH
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.REBUILDING
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.classpaths
import com.toasttab.entangler.analyzer.api.isResource
import com.toasttab.entangler.analyzer.api.named
import com.toasttab.entangler.analyzer.api.partial
import com.toasttab.entangler.analyzer.api.reread
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.api.topLevelNames
import com.toasttab.entangler.analyzer.api.unbuilt
import com.toasttab.entangler.analyzer.lint.settings.LintFolders
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.settings.LintSource
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Android lint on one Kotlin file, one of a module's own Gradle scripts or one of its XML resource files, described as a
 * one-module project. A resource file is given with the other XML resource files of its source set and of the main one, so
 * that lint's checks across a module's resources run on all of them. Lint is told what it was given and leaves out the
 * checks that say they need more, such as the module's sources beside its resources. Its version, configuration, baseline and custom checks are the ones the module's build names. The module's lint options,
 * classpath and SDK come from the lint model the build wrote.
 *
 * A Kotlin file of the module's tests or test fixtures is analyzed with none of the module's resources and without the resource
 * classes the lint task leaves out for it, and then reported on against the resources of the main sources, as that task does.
 *
 * Lint itself runs in the module's tool half, loaded next to the lint jars, which keeps the compiler environment for a classpath
 * alive between requests.
 */
internal class LintAnalyzer(
    private val host: Host
) : Analyzer {
    override val id = LINT
    override val cost = COST
    override val restsOn = setOf(Ground.SOURCE, Ground.COMPILES)
    override val standIn = LintStandIn
    override val tooling = LintTooling

    /**
     * What a run needs besides the content.
     *
     * @property config the build's lint configuration, relative to the checkout
     * @property around the other files of the checkout the run reads where they are, relative to it
     * @property beside the other resource files lint is given with a resource file, relative to the checkout
     * @property manifest the manifest lint is given as the module's merged one, or null for a module that has none
     * @property named the module's Kotlin files that a Kotlin file names, which lint reads as source with it
     * @property resources names what the module's resource directories hold, which lint looks resources up in for a Kotlin file
     * @property folders the module's test and test-fixture source directories that exist, for a Kotlin file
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
        val folders: TestFolders,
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

    private val tools = host.tools.pool(LintSettings::class.java)
    private val lintCache = host.scratch.cache.resolve("lint").createDirectories()
    private val mergedFrom = ConcurrentHashMap<Path, String>()
    private val heldResources = host.fresh<List<Path>, String>()

    override fun plan(target: Target): Plan {
        val checkout = target.checkout
        val disk = host.files
        val kind =
            when {
                target.relPath.endsWith(KOTLIN) -> Kind.KOTLIN
                target.relPath.substringAfterLast('/') in PROJECT_SCRIPTS -> Kind.SCRIPT
                isResource(target.relPath) -> Kind.RESOURCE
                else -> return Plan.NotApplicable
            }
        val owner = host.build.wiring(checkout).owner(target.relPath) ?: return Plan.NotApplicable
        if (kind == Kind.SCRIPT && owner.dir != target.relPath.substringBeforeLast('/', "")) {
            return Plan.NotApplicable
        }
        val lint = owner.lint ?: return Plan.NotApplicable
        if (lint.classpath.isEmpty()) {
            return Plan.Skip("tool", lint.unable?.let { "Gradle could not resolve lint's jars: $it" } ?: UNREPORTED, sync = lint.unable == null)
        }
        val tool = host.build.jars(checkout, lint.classpath)
        tool.missing?.let { return Plan.Skip("tool", "$it is gone, a jar of lint: sync again", sync = true) }
        tool.partial?.let { return Plan.Skip("tool", partial(it)) }
        val checks =
            lint.checks.map { check ->
                if (!check.endsWith(".jar")) {
                    return Plan.Skip("rules", "lint check $check is not one this tool fetches")
                }
                val built = host.build.built(checkout, check) ?: return host.build.wiring(checkout).unbuilt("rules", check)
                host.build.whole(built) ?: return Plan.Skip("rules", partial(check))
            }
        val groovy = lint.groovy.map(Path::of).filter(disk::exists)
        val classpaths =
            if (kind == Kind.KOTLIN) {
                host.classpaths(target) { return it }.filter(::checked).ifEmpty { return Plan.NotApplicable }
            } else {
                listOf(uncompiled(target, owner.dir, groovy) { return it })
            }
        val baseline = lint.baseline?.let { checkout.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { checkout.root.resolve(it) }
        val half = host.tools.directory.resolve(TOOL_HALF)
        val toolClasspath = tool.files + groovy + listOf(half)
        val toolStamp = sha256("${tool.stamp}|${disk.stamp(listOf(half) + groovy)}")
        val beside = if (kind == Kind.RESOURCE) resourcesBeside(checkout.root, target.relPath) else emptyList()
        val around = directoryConfigs(target) + listOfNotNull(CATALOG.takeIf { kind == Kind.SCRIPT })
        val runs =
            classpaths.map { classpath ->
                val loaded = checks + classpath.checks
                val manifest = lintManifest(checkout.root, classpath, disk, mergedFrom)
                val named = if (kind == Kind.KOTLIN) named(target, classpath) else emptyList()
                val resources = if (kind == Kind.KOTLIN) held(classpath.facts.resources) else ""
                val folders = if (kind == Kind.KOTLIN) existing(classpath.facts.tests, disk::exists) else TestFolders.NONE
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
                        folders,
                    )
                val settings =
                    loaded + listOf(config, baseline) + (around + beside).map { checkout.root.resolve(it) } + manifest?.reads.orEmpty()
                val read = sha256(named.joinToString("|") { "${it.path}:${sha256(it.content)}" })
                val answered =
                    listOf(folders.unit, folders.instrumented, folders.fixtures).joinToString("#") { directories ->
                        directories.joinToString("|") { checkout.root.relativize(it).toString() }
                    }
                val parts =
                    listOf(
                        toolStamp,
                        disk.identity(settings),
                        manifest?.unsure.orEmpty(),
                        environment(inputs),
                        read,
                        resources,
                        answered,
                    )
                inputs to parts.joinToString("#")
            }
        val first = runs.first().first
        val kept = Plan.Session("$id:${environment(first)}", "$id:${first.classpath.origin}", runs.map { environment(it.first) })
        return Plan.Run(runs.joinToString("+") { it.second }, kept) { together(runs.map { analyze(it.first) }) }
    }

    /** The module's Kotlin files that the target names, up to [MAX_NAMED_SOURCES], each as it is on disk. */
    private fun named(target: Target, classpath: ModuleClasspath): List<LintSource> =
        named(target.checkout.root.resolve(target.relPath), target.content, classpath.sources) { host.files.names(it, ::topLevelNames) }
            .take(MAX_NAMED_SOURCES)
            .mapNotNull { file -> host.files.source(file)?.let { LintSource(file.toString(), it) } }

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
                roots
                    .flatMapIndexed { index, root ->
                        entries(root).flatMap { type -> entries(type).map { "$index/${type.name}/${it.name}" to it } }
                    }
                    .sortedBy { it.first }
            val contents = host.files.identity(files.map { (_, file) -> file.takeIf { it.name.endsWith(XML) } })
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

    /** That no lint model is built for [module], with the task that writes the one of its main sources when a sync named it. */
    private fun unmodeled(target: Target, module: String): Plan.Skip {
        val owner = host.build.wiring(target.checkout).owner(target.relPath)
        val writer = owner?.compile?.writer(MAIN_SOURCES)?.let(owner::named)
        val next = writer?.let { "$it writes it" } ?: "the sync named no task that writes one"
        return Plan.Skip("classpath", "no worktree has built a lint model for $module ($next)", listOfNotNull(writer))
    }

    /**
     * The main sources' classpath of the [module] that a Gradle script or a resource file is in, for the lint options and the
     * kind of module it names. Lint reads a script's own lines and nothing the module compiles against.
     */
    private inline fun uncompiled(target: Target, module: String, groovy: List<Path>, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        if (module.isEmpty()) {
            otherwise(Plan.Skip("module", "the files of the root project are not ones lint is run on here"))
        }
        if (target.relPath.endsWith(GROOVY_SCRIPT) && groovy.isEmpty()) {
            otherwise(Plan.Skip("tool", "which Groovy the build runs on is not known until the build is synced again", sync = true))
        }
        return host.build.classpath(target.checkout, module, MAIN_SOURCES) ?: otherwise(unmodeled(target, module))
    }

    /** Names what a run's compiler environment is built from. A Gradle script's has no classpath. */
    private fun environment(inputs: Inputs): String =
        if (inputs.kind == Kind.SCRIPT) "${inputs.classpath.identity}:${inputs.kind}" else inputs.classpath.identity

    override fun trim(idle: Duration) {
        tools.askCreated(id) { it.trim(idle) }
        host.scratch.trim()
    }

    override fun release(environments: Collection<String>): Int {
        val closed = tools.askCreated(id) { it.release(environments.toList()) }.sum()
        environments.forEach(host.scratch::release)
        return closed
    }

    override fun kept(): String =
        "${tools.askCreated(id) { it.count() }.sum()} sessions"

    /** Every `lint.xml` that could apply to the target, from its directory up, whether or not it exists. */
    private fun directoryConfigs(target: Target): List<String> =
        generateSequence(target.relPath.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }
            .takeWhile { it.isNotEmpty() }
            .map { "$it/lint.xml" }
            .toList()

    /**
     * What lint finds. A run in which lint reports an error of its own is a failure, because its findings may be incomplete,
     * and one that fails after a build rewrote what the file compiles against says to check again.
     * A run in which a check read the merged manifest says nothing when the manifest it was given may not be the one a build
     * would merge. What a check gathers across files to judge an application by is left out: here it gathered from one file.
     */
    private fun analyze(inputs: Inputs): Verdict {
        val (reply, prefix) =
            try {
                run(inputs)
            } catch (failure: Exception) {
                if (!steady(inputs)) {
                    return REBUILDING
                }
                throw failure
            }
        if (reply.outcome == ToolOutcome.UNABLE) {
            return if (steady(inputs)) Verdict(Outcome.FAILED, emptyList(), reply.note) else REBUILDING
        }
        val cold = !reply.reused
        reply.findings.firstOrNull { it.rule == INTERNAL_ERROR }?.let {
            return if (steady(inputs)) Verdict(Outcome.FAILED, emptyList(), it.message.take(NOTE_LENGTH), cold) else REBUILDING
        }
        if (reply.outcome == ToolOutcome.UNSURE) {
            return Verdict(Outcome.DEGRADED, emptyList(), reply.note, cold)
        }
        // A finding at no line comes from a check that looks across the project's files, and here it sees only this one.
        val findings =
            reply.findings
                .filter {
                    it.rule !in ABOUT_THE_RUN &&
                        (it.severity == "Error" || it.severity == "Fatal") &&
                        it.file.removePrefix(prefix).endsWith(inputs.target.relPath) &&
                        it.line > 0 &&
                        !beyond(inputs, it)
                }
                .map { Finding(id, it.rule, it.message, it.line, it.column) }
        return Verdict(Outcome.OK, findings, reply.note, cold)
    }

    /**
     * Whether the classpath a Kotlin file was compiled against is still one the file compiles against, with every entry
     * there. Any other kind of file is compiled against nothing a build rewrites.
     */
    private fun steady(inputs: Inputs): Boolean {
        val classpath = inputs.classpath
        if (inputs.kind != Kind.KOTLIN) {
            return true
        }
        if (!classpath.entries.all(host.files::exists)) {
            return false
        }
        host.reread(inputs.target, classpath)
        return host.classpaths(inputs.target) { return false }.any { it.stamp == classpath.stamp }
    }

    /**
     * Whether [issue], found in a resource file, says a class is missing that the module's sources declare and the build has yet
     * to compile. Lint looks a class up among the compiled ones, and is given none of the module's sources with a resource file.
     */
    private fun beyond(inputs: Inputs, issue: ToolFinding): Boolean {
        if (inputs.kind != Kind.RESOURCE) {
            return false
        }
        val module = inputs.target.checkout.root.resolve(inputs.classpath.module)
        return issue.rule == MISSING_CLASS && declaredInSources(module, issue.message, host.files::exists)
    }

    /**
     * Runs lint in the tree kept for the classpath, which one run holds at a time, as it does the classpath's compiler
     * environment. Returns what lint made of it and what the files of the tree are named under.
     */
    private fun run(inputs: Inputs): Pair<ToolReply, String> =
        host.scratch.kept(environment(inputs), inputs.target.relPath, inputs.target.content) { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.checkout.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            inputs.around.forEach { shadow.mirror(root.resolve(it), it) }
            val beside = inputs.beside.mapNotNull { shadow.mirror(root.resolve(it), it) }
            if (inputs.kind == Kind.RESOURCE) {
                resourceRoots(target.relPath).forEach { shadow.keep(it, inputs.beside) }
            }
            val report = shadow.root.resolve("lint-report.xml")
            report.deleteIfExists()
            val manifest = inputs.manifest?.let { shadow.write("${classpath.module}/AndroidManifest.xml", it.text) }
            val deferred = inputs.kind == Kind.KOTLIN && classpath.facts.kind != SourceKind.MAIN
            val partial = shadow.root.resolve(PARTIAL_RESULTS).takeIf { deferred }
            val descriptor = shadow.write("lint-project.xml", descriptor(shadow, inputs, manifest, beside, partial))
            val args = mutableListOf("--project", descriptor.toString(), "--xml", report.toString())
            args += listOf("--quiet", "--offline", "--nolines", "--exitcode", "--fullpath", "--cache-dir", lintCache.toString())
            if (config != null) {
                args += listOf("--config", config.toString())
            }
            if (inputs.baseline != null) {
                val slice = host.baselines.slice(inputs.baseline, target.relPath.substringAfterLast('/'), ::lintBaseline)
                args += listOf("--baseline", slice.toString())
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
            val settings =
                LintSettings(
                    args = args,
                    report = report.toString(),
                    empty = host.scratch.empty.toString(),
                    beside = inputs.named,
                    checkTestSources = options.checkTestSources,
                    everyResource = inputs.kind == Kind.RESOURCE,
                    manifestUnsure = inputs.manifest?.unsure,
                    sourceSet = if (inputs.kind == Kind.KOTLIN) classpath.facts.kind.name else "",
                    resources = if (inputs.kind == Kind.KOTLIN) classpath.facts.resources.map { it.toString() } else emptyList(),
                    resourcesStamp = inputs.resources,
                    partial = partial?.toString(),
                    backported = classpath.facts.backported.map { it.toString() },
                    folders = lintFolders(inputs.folders, root, shadow.root, shadow.file),
                )
            val request =
                ToolRequest(
                    path = shadow.file.toString(),
                    content = target.content,
                    checkout = root.toString(),
                    environment = environment(inputs),
                    limit = host.limits.sessions,
                    settings = settings,
                )
            tools.ask(id, inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) } to "${shadow.root}/"
        }

    private fun descriptor(shadow: KeptTree, inputs: Inputs, manifest: Path?, beside: List<Path>, partial: Path?): String =
        buildString {
            val classpath = inputs.classpath
            val compiled = inputs.kind == Kind.KOTLIN
            val resolved = inputs.kind != Kind.SCRIPT
            append("<project incomplete=\"true\">\n")
            append("<root dir=\"${escape(shadow.root.toString())}\"/>\n")
            classpath.boot
                .firstOrNull {
                    it.fileName.toString() == "android.jar"
                }
                ?.parent
                ?.parent
                ?.parent
                ?.let { append("<sdk dir=\"${escape(it.toString())}\"/>\n") }
            append(
                "<module name=\"${escape(classpath.module)}\" android=\"${classpath.android}\" library=\"${classpath.library}\"" +
                    " compute_source_roots=\"false\""
            )
            if (classpath.compileTarget.isNotEmpty()) {
                append(" compile-sdk-version=\"${escape(classpath.compileTarget)}\"")
            }
            classpath.facts.desugaring?.let { append(" desugar=\"${escape(it)}\"") }
            partial?.let { append(" partial-results-dir=\"${escape(it.toString())}\"") }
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
                val given = classpath.entries.filter { it !in classpath.facts.withheld }
                given.forEach { append("<classpath jar=\"${escape(it.toString())}\"/>\n") }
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

/** Those of [folders] that [exists] says are there, which are the ones a build's lint task names to lint. */
internal fun existing(folders: TestFolders, exists: (Path) -> Boolean): TestFolders =
    TestFolders(folders.unit.filter(exists), folders.instrumented.filter(exists), folders.fixtures.filter(exists))

/**
 * What lint's project answers with for [folders] of the checkout at [checkout] when lint reads [file] in the tree at [tree],
 * which holds the checkout's files at the paths they have in it: each directory, and after it where the tree has it when
 * [file] is in it there. A check compares these with the file lint reads and with the module's files where they are.
 */
internal fun lintFolders(folders: TestFolders, checkout: Path, tree: Path, file: Path): LintFolders {
    fun answered(directories: List<Path>): List<String> =
        directories
            .flatMap { directory ->
                val kept = tree.resolve(checkout.relativize(directory))
                listOfNotNull(directory, kept.takeIf(file::startsWith))
            }
            .map { it.toString() }
    return LintFolders(answered(folders.unit), answered(folders.instrumented), answered(folders.fixtures))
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
    resourceRoots(relPath)
        .flatMap { resources ->
            entries(root.resolve(resources)).flatMap { type ->
                entries(type).filter { it.name.endsWith(XML) }.map { "$resources/${type.name}/${it.name}" }
            }
        }
        .filter { it != relPath }
        .sorted()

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
    return entries(module.resolve("src")).any { sourceSet ->
        SOURCE_DIRECTORIES.any { directory -> SOURCE_KINDS.any { exists(sourceSet.resolve("$directory/$file$it")) } }
    }
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val INTERNAL_ERROR = "LintError"
private const val GROOVY_SCRIPT = ".gradle"
internal const val XML = ".xml"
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

/** The id of the analyzer, which its findings are told under. */
internal const val LINT = "lint"

/** Lint is the costliest analyzer to run. */
private const val COST = 50
private const val TOOL_HALF = "analyzer-lint-tool.jar"
private const val PARTIAL_RESULTS = "lint-partial"

/** The Gradle scripts in a project's directory that are the project's own, which lint reads when the project runs it. */
internal val PROJECT_SCRIPTS = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")

/** The version catalog a build script's dependencies name, relative to the checkout. */
private const val CATALOG = "gradle/libs.versions.toml"
