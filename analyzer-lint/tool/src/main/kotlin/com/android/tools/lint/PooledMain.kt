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

package com.android.tools.lint

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.ide.common.resources.ResourceRepository
import com.android.resources.ResourceType
import com.android.tools.lint.checks.DesugaredMethodLookup
import com.android.tools.lint.client.api.LintDriver
import com.android.tools.lint.client.api.LintDriver.DriverMode
import com.android.tools.lint.client.api.LintListener
import com.android.tools.lint.client.api.LintRequest
import com.android.tools.lint.client.api.ResourceReference
import com.android.tools.lint.client.api.ResourceRepositoryScope
import com.android.tools.lint.client.api.UastParser
import com.android.tools.lint.detector.api.Context
import com.android.tools.lint.detector.api.INSTRUMENTATION_TEST_FOLDERS
import com.android.tools.lint.detector.api.Incident
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.PartialResult
import com.android.tools.lint.detector.api.Project
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.SourceSetType
import com.android.tools.lint.detector.api.TEST_FIXTURES_FOLDERS
import com.android.tools.lint.detector.api.TextFormat
import com.android.tools.lint.detector.api.UNIT_TEST_FOLDERS
import com.toasttab.entangler.analyzer.lint.tool.DirectoryReaders
import com.toasttab.entangler.analyzer.lint.tool.InMemoryClasses
import com.toasttab.entangler.analyzer.lint.tool.InMemoryResolution
import com.toasttab.entangler.analyzer.lint.tool.Pass
import com.toasttab.entangler.analyzer.lint.tool.Seat
import com.toasttab.entangler.analyzer.lint.tool.Surroundings
import com.toasttab.entangler.analyzer.lint.tool.Unanswered
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.RebuiltJars
import com.toasttab.entangler.analyzer.shared.kotlinFile
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.KotlinStaticProjectStructureProvider
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UastFacade
import org.jetbrains.uast.visitor.AbstractUastVisitor
import org.w3c.dom.Document
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.file.Path

/**
 * Lint's command-line entry point with one difference: the compiler environment for a classpath is built once, kept in its
 * [seat] and reused by later runs, and the one Kotlin file under analysis comes from memory instead of the environment's source
 * index. A resource file is read from disk, and the classes it names are looked up in the kept environment. A build script is
 * read from disk in an environment of its own, as lint's entry point does. Argument parsing,
 * configuration, detectors, baseline and reporting are lint's own code.
 *
 * Lint is told the scope of what it was given, which it infers from the files the project lists as an editor's lint does for an
 * open file. Each issue declares the scopes it can be told from, so lint itself leaves out the checks that need more, where
 * the entry point would run every check that does not need all of a project's sources, resources or classes. A manifest that
 * may not be the one a build would merge is not among what lint is told it was given.
 *
 * The run notes whether a check read the merged manifest, and which issues' checks gathered what they found to judge an
 * application by at the end: in this run they gathered from one file.
 *
 * A build's lint task analyzes test sources and test fixtures on their own, with none of the module's resources, and keeps what
 * a check could not settle without them. Its report then has each such check settle its findings against the main sources'
 * resources. A run of [Pass.ANALYSIS] and one of [Pass.REPORT] after it, which lint's command line is told as `--analyze-only`
 * and `--report-only`, do the same: both are lint's own code, and the second reads what the first left in the directory the
 * lint project names for partial results.
 *
 * It lives in lint's package because the client it extends is package-private.
 *
 * @param seat where the environment for this run's classpath is kept; the caller holds it for the whole run
 * @param emptyDirectory an existing directory with nothing in it, used as the kept environment's only source root
 * @param file where the content under analysis is on disk, as the lint project lists it
 * @param beside other Kotlin files of the module by path, served from memory with it, so that what the content uses of them
 * is read from source and not from the classes the build last compiled
 * @param checkTestSources whether every check also runs on test sources
 * @param everyResource whether the project lists every resource file its module's checks across resources read
 * @param mergedManifest whether the manifest the project lists is the one a build would merge for the module
 * @param surroundings what else the build's lint task gives lint for a Kotlin file
 * @param pass which part of a lint run this is
 */
class PooledMain(
    private val seat: Seat,
    private val emptyDirectory: File,
    private val file: File,
    private val content: String,
    private val beside: Map<Path, String>,
    private val checkTestSources: Boolean,
    private val everyResource: Boolean,
    private val mergedManifest: Boolean,
    private val surroundings: Surroundings,
    private val pass: Pass,
) : Main() {
    /** Whether the run used an environment that an earlier run built. */
    var reused = false
        private set

    /** Whether lint took the file from memory. A run that did not is not a valid result. */
    var served = false
        private set

    /** Whether a check read the module's merged manifest. */
    var readManifest = false
        private set

    /** The issues whose checks gathered what they found across files. */
    val gathered: MutableSet<String> = mutableSetOf()

    private val canonical = file.canonicalFile
    private val kotlin = file.name.endsWith(KOTLIN)
    private val sourceSet = SourceSetType.entries.firstOrNull { it.name == surroundings.sourceSet }
    private var pooled = false
    private var pin: Any? = null
    private var loaded: KtFile? = null
    private var classes: InMemoryClasses? = null
    private val unanswered = Unanswered()

    override fun run(args: Array<String>): Int {
        try {
            val state = ArgumentState()
            val flags = FLAGS.get(this) as LintCliFlags
            val client = PooledClient(flags, state, checkNotNull(CLIENT_ID.call(null, args)) as String)
            var exit = checkNotNull(PARSE_ARGUMENTS.call(this, args, client, state)) as Int
            flags.isCheckTestSources = checkTestSources
            if (exit != LintCliFlags.ERRNO_INTERNAL_CONTINUE) {
                return exit
            }
            INITIALIZE_PATH_VARIABLES.call(this, state, client)
            INITIALIZE_CONFIGURATIONS.call(this, client, state)
            exit = checkNotNull(INITIALIZE_REPORTERS.call(this, client, state)) as Int
            if (exit != LintCliFlags.ERRNO_INTERNAL_CONTINUE) {
                return exit
            }
            val request = checkNotNull(CREATE_LINT_REQUEST.call(null, client, state)) as LintRequest
            return checkNotNull(RUN.call(this, client, request, state)) as Int
        } catch (failure: Throwable) {
            seat.dispose()
            throw failure
        } finally {
            classes?.files = emptyList()
            classes = null
            seat.environment?.let { Leftovers.clear(it.ideaProject) }
            pin = null
        }
    }

    private inner class PooledClient(
        flags: LintCliFlags,
        state: ArgumentState,
        clientName: String
    ) : MainLintClient(flags, state, clientName) {
        override fun configureLintRequest(request: LintRequest) {
            super.configureLintRequest(request)
            val projects = request.getProjects() ?: return
            val given = Scope.infer(projects)
            if (projects.any { project -> project.subset.orEmpty().any { it.name.endsWith(KOTLIN_SCRIPT) } }) {
                given += Scope.JAVA_FILE
            }
            if (everyResource) {
                given += Scope.ALL_RESOURCE_FILES
            }
            if (!mergedManifest) {
                given -= Scope.MANIFEST
            }
            request.setScope(given)
        }

        override fun getMergedManifest(project: Project): Document? {
            readManifest = true
            return super.getMergedManifest(project)
        }

        override fun getPartialResults(project: Project, issue: Issue): PartialResult {
            gathered += issue.id
            return super.getPartialResults(project, issue)
        }

        override fun initializeProjects(driver: LintDriver?, knownProjects: Collection<Project>) {
            driver?.addLintListener { running, type, _, _ ->
                if (type == LintListener.EventType.STARTING) {
                    val checked = running.registry.issues.filter { it.implementation.isAdequate(running.scope) && it.id !in flags.suppressedIds }
                    flags.suppressedIds += DirectoryReaders.among(checked).map { it.id }
                }
            }
            if (!file.name.endsWith(KOTLIN) || pass == Pass.REPORT) {
                served = true
            }
            if (!file.name.endsWith(KOTLIN) && !file.name.endsWith(XML)) {
                super.initializeProjects(driver, knownProjects)
                return
            }
            val projects = knownProjects.flatMap { listOf(it) + it.allLibraries }.distinct()
            val manual = projects.filterIsInstance<ManualProject>()
            val kept = seat.environment
            if (manual.size != projects.size || (driver?.mode == DriverMode.MERGE && kept == null)) {
                super.initializeProjects(driver, knownProjects)
                return
            }
            if (kept != null) {
                uastEnvironment = kept
                projects.forEach { it.ideaProject = kept.ideaProject }
                reused = true
            } else {
                val libraries = manual.flatMap { it.getJavaLibraries(true) + it.testLibraries }.map { it.path }
                val folders = manual.map { Folders(it.javaSourceFolders, it.testSourceFolders, it.generatedSourceFolders) }
                manual.forEach {
                    it.setSources(listOf(emptyDirectory), emptyList())
                    it.setTestSources(emptyList(), emptyList())
                    it.setGeneratedSources(emptyList(), emptyList())
                }
                try {
                    RebuiltJars.fresh(libraries) { super.initializeProjects(driver, knownProjects) }
                } finally {
                    manual.zip(folders).forEach { (project, original) ->
                        project.setSources(original.main, emptyList())
                        project.setTestSources(original.test, emptyList())
                        project.setGeneratedSources(original.generated, emptyList())
                    }
                }
                seat.environment = checkNotNull(uastEnvironment)
            }
            InMemoryResolution.install()
            pooled = true
            if (kotlin && sourceSet != null && surroundings.backported.isNotEmpty()) {
                projects.forEach { it.putClientProperty(sourceSet, backported()) }
            }
            if (kotlin) {
                projects.forEach {
                    it.putClientProperty(UNIT_TEST_FOLDERS, surroundings.unitTests)
                    it.putClientProperty(INSTRUMENTATION_TEST_FOLDERS, surroundings.instrumentedTests)
                    it.putClientProperty(TEST_FIXTURES_FOLDERS, surroundings.testFixtures)
                }
            }
        }

        /** What the build desugars, read once for the files that list it. Lint looks it up under the kind of sources it is checking. */
        private fun backported(): DesugaredMethodLookup {
            val files = surroundings.backported
            return seat.backported?.takeIf { it.first == files }?.second
                ?: DesugaredMethodLookup.createDesugaredMethodLookup(files).also { seat.backported = files to it }
        }

        /**
         * The module's resources for a Kotlin file, read once and kept until the files they were read from change. Lint's own
         * client reads a project's resource directories again on every run. An analysis that a report follows is given none.
         */
        override fun getResources(project: Project, scope: ResourceRepositoryScope): ResourceRepository {
            if (!kotlin || scope == ResourceRepositoryScope.ANDROID) {
                return super.getResources(project, scope)
            }
            if (pass == Pass.ANALYSIS) {
                return unanswered.noting(LintResourceRepository.Companion.EmptyRepository)
            }
            val kept =
                seat.resources?.takeIf { it.first == surroundings.resourcesStamp }?.second
                    ?: LintResourceRepository
                        .createFromFolder(this, surroundings.resources.asSequence(), null, null, ResourceNamespace.TODO())
                        .also { seat.resources = surroundings.resourcesStamp to it }
            return if (pass == Pass.REPORT) kept else unanswered.noting(kept)
        }

        /** Leaves out what a check says of code that names a resource it asked the module's resources for and read nothing of. */
        override fun report(context: Context, incident: Incident, format: TextFormat) {
            if (unanswered.explains(incident.issue) { named(incident) }) {
                return
            }
            super.report(context, incident, format)
        }

        /** The resources the code a finding is about names, by type and name. */
        private fun named(incident: Incident): Set<Pair<ResourceType, String>> {
            val named = mutableSetOf<Pair<ResourceType, String>>()
            (incident.scope as? UElement)?.accept(
                object : AbstractUastVisitor() {
                    override fun visitElement(node: UElement): Boolean {
                        ResourceReference.get(node)?.let { named += it.type to it.name }
                        return false
                    }
                }
            )
            return named
        }

        override fun disposeProjects(knownProjects: Collection<Project>) {
            if (pooled) {
                uastEnvironment = null
            }
            super.disposeProjects(knownProjects)
        }

        override fun getUastParser(project: Project?): UastParser =
            if (pooled) InMemoryParser(project) else super.getUastParser(project)

        private inner class InMemoryParser(
            project: Project?
        ) : LintCliUastParser(project) {
            init {
                // The kept environment can look classes up before any source is parsed, which a check on a resource file asks of it.
                prepared = true
            }

            override fun parse(context: JavaContext): UFile? {
                if (sourceSet != null) {
                    context.sourceSetType = sourceSet
                    context.isTestSource = sourceSet != SourceSetType.MAIN
                }
                if (context.uastFile != null) {
                    return context.uastFile
                }
                check(context.file.canonicalFile == canonical) { "lint asked for ${context.file}, which is not the file under analysis" }
                val source = loaded ?: load().also { loaded = it }
                served = true
                val skipped = context.driver.skipAnnotations
                if (skipped != null && isAnnotatedWithSkipAnnotation(source, skipped)) {
                    return null
                }
                return UastFacade.convertElementWithParent(source, UFile::class.java) as? UFile
            }

            @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
            private fun load(): KtFile {
                val structure = KotlinProjectStructureProvider.getInstance(ideaProject) as KotlinStaticProjectStructureProvider
                val source = kotlinFile(structure.allModules.filterIsInstance<KaSourceModule>().single(), file.toPath(), content, beside)
                pin = analyze(source) { this }
                classes = InMemoryClasses.of(ideaProject).also { it.files = (checkNotNull(source.explicitModule) as KaDanglingFileModule).files }
                return source
            }
        }
    }
}

private const val KOTLIN = ".kt"
private const val XML = ".xml"
private const val KOTLIN_SCRIPT = ".kts"

private class Folders(
    val main: List<File>,
    val test: List<File>,
    val generated: List<File>
)

private fun Method.call(receiver: Any?, vararg arguments: Any?): Any? =
    try {
        invoke(receiver, *arguments)
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    }

private fun hidden(name: String, vararg parameters: Class<*>): Method =
    Main::class.java.getDeclaredMethod(name, *parameters).apply { isAccessible = true }

private val FLAGS = Main::class.java.getDeclaredField("flags").apply { isAccessible = true }
private val CLIENT_ID = hidden("getClientId", Array<String>::class.java)
private val PARSE_ARGUMENTS = hidden("parseArguments", Array<String>::class.java, LintCliClient::class.java, Main.ArgumentState::class.java)
private val INITIALIZE_PATH_VARIABLES = hidden("initializePathVariables", Main.ArgumentState::class.java, LintCliClient::class.java)
private val INITIALIZE_CONFIGURATIONS = hidden("initializeConfigurations", LintCliClient::class.java, Main.ArgumentState::class.java)
private val INITIALIZE_REPORTERS = hidden("initializeReporters", LintCliClient::class.java, Main.ArgumentState::class.java)
private val CREATE_LINT_REQUEST = hidden("createLintRequest", LintCliClient::class.java, Main.ArgumentState::class.java)
private val RUN = hidden("run", LintCliClient::class.java, LintRequest::class.java, Main.ArgumentState::class.java)
