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

package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Refreshed
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.HostTests
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.MAIN_MANIFEST
import com.toasttab.entangler.analyzer.api.MAIN_SOURCES
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.children
import com.toasttab.entangler.descendants
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.parseXml
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.Executor
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Finds the lint model that covers a source set, in the session worktree or a donor, and turns it into a classpath.
 *
 * Each model the build writes names the source directories it covers, so which source sets exist and which are tests comes from
 * the models. [find] answers from what it last saw. When that is older than [fresh] it then looks again on [refresher], so
 * the first request after a build may still get the classpath from before it.
 *
 * @param clock the time of day, which a class directory's time is compared with
 * @param wiring where each module's build writes its lint models and what it builds for the modules that depend on it
 */
internal class ModuleModels(
    fresh: Duration,
    refresher: Executor,
    private val clock: InstantSource,
    private val preferred: (Worktree) -> List<String>,
    private val wiring: (Worktree) -> Wiring
) {
    private sealed interface Library

    /**
     * A library whose jars the model names: one from a repository or a project of the build, named by [key] as a sync names it.
     *
     * @property local the project of the build the library is, or null for one from a repository
     */
    private class Jars(
        val paths: List<Path>,
        val key: String,
        val local: Local?,
        missing: Boolean
    ) : Library {
        /** [local] when a jar the model names for it is gone. */
        val gone = local.takeIf { missing }
    }

    /** A project of the build as a lint model names a library: its [module], its [variant] when the name has one, and whether the library is its test [fixtures]. */
    private class Local(
        val module: String,
        val variant: String?,
        val fixtures: Boolean
    )

    /**
     * Classpath entries that replace a project library's missing jar.
     *
     * @property written changes when the [entries] are built again
     * @property stale the source files to compile beside, which the [entries] are older than
     * @property unbuilt the source set, when nothing was found to stand for it
     */
    private class Stood(
        val entries: List<Path>,
        val written: Long,
        val stale: List<Path>,
        val unbuilt: Unbuilt?
    )

    /** Class directories a build under [root] compiled a module's test fixtures to, last [written] then. */
    private class Lent(
        val entries: List<Path>,
        val written: Long,
        val root: Path
    )

    /** A kind of source set, as a sentence names its classes and as the names of an Android and a JVM project's compile tasks do. */
    private enum class Classes(
        val label: String,
        val android: String,
        val jvm: String
    ) {
        MAIN("classes", "", ""),
        FIXTURES("test fixtures", FIXTURES_SUFFIX, FIXTURES_SUFFIX),
        TESTS("unit tests", UNIT_TEST, "Test")
    }

    private class Dependency(
        val module: String
    ) : Library

    private class Model(
        val place: Located,
        val android: Boolean,
        val library: Boolean,
        val boot: List<Path>,
        val libraries: List<Library>,
        val checks: List<Path>,
        val compileTarget: String,
        val manifest: ManifestFacts?,
        val lint: LintOptions,
        val annotations: List<Path>,
        val desugaring: String?,
        val backported: List<Path>,
    )

    /**
     * What one lint model is for: the source directories it covers, relative to its module, by kind, where the build puts
     * their classes, and the resource directories of its main sources.
     *
     * @property test every directory of test sources
     * @property unit those of [test] the model marks as unit tests
     * @property instrumented those of [test] the model marks as instrumented tests
     * @property resources the resource directories of the main sources, in a model that covers them
     * @property generated the directories the build generates resources into, in a model that covers main sources
     */
    private class Coverage(
        val stamp: Long,
        val variant: String,
        val main: List<String>,
        val test: List<String>,
        val unit: List<String>,
        val instrumented: List<String>,
        val fixtures: List<String>,
        val outputs: List<String>,
        val manifests: List<String>,
        val resources: List<String>,
        val generated: List<String>,
    ) {
        /** What kind of sources [sources] are in this model, or null when it does not cover them. */
        fun kind(sources: String): SourceKind? =
            when {
                main.any { it.under(sources) } -> SourceKind.MAIN
                fixtures.any { it.under(sources) } -> SourceKind.TEST_FIXTURES
                instrumented.any { it.under(sources) } -> SourceKind.INSTRUMENTATION_TESTS
                unit.any { it.under(sources) } -> SourceKind.UNIT_TESTS
                test.any { it.under(sources) } -> SourceKind.UNKNOWN_TEST
                else -> null
            }

        private fun String.under(sources: String): Boolean =
            this == sources || startsWith("$sources/")
    }

    /** What a module gives the modules that compile against it. [written] changes when that is rebuilt. */
    private class Offered(
        val entries: List<Path>,
        val written: Long
    )

    /** A lint model under the checkout at [root] that covers a source set, as sources of [kind]. */
    private class Located(
        val root: Path,
        val directory: Path,
        val coverage: Coverage,
        val kind: SourceKind
    ) {
        val stamp = "$directory:${coverage.stamp}"
        val test = kind.tests
    }

    /**
     * A source set no lint model covers: its [directory] relative to the module, and what a sync found it compiles against.
     *
     * @property hostTests the multiplatform host tests it is part of, or null when it is of another kind
     */
    private class Beyond(
        val directory: String,
        val libraries: List<String>,
        val hostTests: HostTests? = null
    )

    /** The module markers in class directories, and what the directories they are in were last written as, which a new or a removed marker changes. */
    private class Marked(
        val files: List<Path>,
        val written: List<Long>
    )

    private data class Sources(
        val worktree: Worktree,
        val module: String,
        val directory: String,
        val variant: String?
    )

    private class Resolved(
        val model: Model?,
        val classpath: ModuleClasspath?,
        val wiring: Wiring
    )

    private val resolved = Refreshed<Sources, Resolved>(fresh, UNUSED, refresher, ::monotonic, ::look)
    private val coverages = Caffeine.newBuilder().expireAfterAccess(UNUSED).build<Path, Coverage>()
    private val offers = Fresh<String, Offered>(fresh)
    private val markers = Caffeine.newBuilder().expireAfterAccess(UNUSED).build<String, Marked>()

    /**
     * The classpath that [sources] of [module] compile against, or null when no worktree has built a model that covers them.
     * Missing models are checked on every request.
     *
     * @param sources a source set's directory relative to the module, such as `src/testFixtures`
     */
    fun find(worktree: Worktree, module: String, sources: String): ModuleClasspath? =
        find(worktree, module, sources, null)

    private fun find(worktree: Worktree, module: String, sources: String, variant: String?): ModuleClasspath? =
        seen(Sources(worktree, module, sources, variant)).classpath

    /** Resolves [sources] of [module] again now, for the usual variant and each one the worktree's commands have asked lint for. */
    fun reread(worktree: Worktree, module: String, sources: String) {
        (listOf(null) + preferred(worktree)).forEach { resolved.again(Sources(worktree, module, sources, it)) }
    }

    /**
     * The cached resolution of [sources], resolved again when it has no classpath or a sync has changed the worktree's wiring
     * since, so that the classpath the sync found for the sources is used at once.
     */
    private fun seen(sources: Sources): Resolved =
        resolved.get(sources).takeIf { it.classpath != null && it.wiring === wiring(sources.worktree) } ?: resolved.again(sources)

    /**
     * The classpaths [sources] compile against for the variants the worktree's commands have asked lint for, one for each. A
     * variant whose model is not written stands on the model [find] uses. None when no command has asked for a variant.
     */
    fun asked(worktree: Worktree, module: String, sources: String): List<ModuleClasspath> =
        preferred(worktree).mapNotNull { find(worktree, module, sources, it) }.distinctBy { it.origin }

    /**
     * The classpath [sources] compile against for [variant], a variant other than the usual one: the usual variant's classpath
     * without the dependencies a sync found only the usual variant to have, and with those it found only [variant] to have.
     * Null when the sync found nothing that tells the two apart, when [sources] are neither the main sources nor the unit
     * tests, which every variant compiles, when the usual classpath is not that of a lint model of the variant the sync told
     * the others apart from, or when a jar only [variant] compiles against is gone.
     */
    fun of(worktree: Worktree, module: String, sources: String, variant: String): ModuleClasspath? {
        val kind = KINDS[sources] ?: return null
        val found = seen(Sources(worktree, module, sources, null))
        val model = found.model ?: return null
        val usual = found.classpath?.takeIf { it.modeled && it.test == (kind == TEST_KIND) } ?: return null
        val apart = found.wiring.at(module)?.compile?.apart?.takeIf { it.from.equals(usual.variant, ignoreCase = true) } ?: return null
        val difference = apart.kinds[kind]?.entries?.firstOrNull { it.key.equals(variant, ignoreCase = true) }?.value ?: return null
        val lacked = difference.lacks.toSet()
        val removed = difference.lacks.mapNotNullTo(mutableSetOf(), ::jar)
        model.libraries.forEach { library ->
            when (library) {
                is Jars ->
                    if (library.key in lacked) {
                        removed += library.paths
                    }

                is Dependency ->
                    if ("$PROJECT:${library.module.replace('/', ':')}" in lacked) {
                        removed += offer(worktree, model.place.root, library.module).entries
                    }
            }
        }
        difference.lacks.mapNotNull(::directory).forEach { removed += offer(worktree, worktree.root, it).entries }
        val jars = difference.has.mapNotNull(::jar)
        if (!jars.all { it.exists() }) {
            return null
        }
        val gained = difference.has.mapNotNull(::directory).flatMap { offer(worktree, worktree.root, it).entries } + jars
        val listed = ClassListing.of(gained - usual.entries.toSet(), clock.instant())
        return usual.of(variant, (gained + usual.entries.filter { it !in removed }).distinct(), listed)
    }

    private fun jar(reported: String): Path? =
        reported.takeIf { it.startsWith('/') }?.let(Path::of)

    private fun directory(reported: String): String? =
        reported.takeIf { it.startsWith(PROJECT) }?.removePrefix(PROJECT)?.trim(':')?.replace(':', '/')

    /** The model that covers [sources] now and its classpath with what has been rebuilt since [known] was read. */
    private fun look(sources: Sources, known: Resolved?): Resolved {
        val wired = wiring(sources.worktree)
        val project = wired.at(sources.module)
        val covering = locate(sources, project, sources.directory)
        val beyond = if (covering == null) beyond(sources, project) else null
        val place = covering ?: beyond?.let { tested(it, sources, project) }
        val model = place?.let { known?.model?.takeIf { last -> last.place.stamp == it.stamp } ?: parse(it, sources.module, project) }
        return Resolved(model, model?.let { assemble(sources.worktree, project, sources.module, it, known?.classpath, beyond) }, wired)
    }

    /**
     * The variant the source set of [sources], which no lint model covers, is compiled for: the one wanted when [project] has a
     * task that compiles the source set for it, else the first its compile tasks name, and the one wanted when they name none.
     */
    private fun suited(sources: Sources, project: ProjectWiring?): String? {
        val named = sources.directory.removePrefix("src/").replaceFirstChar(Char::uppercase)
        val compiled =
            project?.compiles.orEmpty().mapNotNull { task ->
                COMPILERS.firstNotNullOfOrNull { compiler ->
                    task.removePrefix("compile").takeIf { it.endsWith(named + compiler) }?.removeSuffix(named + compiler)
                }
            }
        val variants = compiled.filter { it.isNotEmpty() }.map { it.replaceFirstChar(Char::lowercase) }
        return sources.variant?.takeIf { it in variants } ?: variants.firstOrNull() ?: sources.variant
    }

    /** What a sync found that [sources] compile against, when they are a source set no lint model is written for. */
    private fun beyond(sources: Sources, project: ProjectWiring?): Beyond? {
        val hostTests = project?.compile?.hostTests
        if (hostTests != null && hostTests.sources.any { it.startsWith("${sources.module}/${sources.directory}/") }) {
            return Beyond(sources.directory, hostTests.libraries, hostTests)
        }
        val name = sources.directory.removePrefix("src/")
        val libraries = project?.compile?.libraries.orEmpty()
        return libraries.entries
            .firstOrNull { (kind, _) ->
                kind !in MODELED && name.startsWith(kind)
            }
            ?.let { Beyond(sources.directory, it.value) }
    }

    /**
     * The model of the main sources that [beyond] tests: those the host tests of a multiplatform project declare, and otherwise
     * the main sources of the variant the source set is compiled for.
     */
    private fun tested(beyond: Beyond, sources: Sources, project: ProjectWiring?): Located? {
        val hostTests = beyond.hostTests ?: return locate(sources.copy(variant = suited(sources, project)), project, MAIN_SOURCES)
        return hostTests.main.firstNotNullOfOrNull { locate(sources, project, it.removePrefix("${sources.module}/")) }
    }

    /**
     * The model that covers [directory] of the module of [sources], which is [project], in its worktree, else the one most
     * recently written in another checkout. A model of the variant the sources are wanted for comes first, then one of the usual
     * variant. One that names a library jar that is gone comes after every one whose jars are all there.
     */
    private fun locate(sources: Sources, project: ProjectWiring?, directory: String): Located? {
        val worktree = sources.worktree
        val written = project?.compile?.models ?: return null
        val asked = written.filter { location -> sources.variant?.let { location.contains(it, ignoreCase = true) } == true }
        val others = written - asked.toSet()

        fun under(root: Path, locations: List<String>): List<Located> =
            locations.mapNotNull { location ->
                val place = root.resolve(location)
                coverage(place)?.let { covered -> covered.kind(directory)?.let { Located(root, place, covered, it) } }
            }
        val elsewhere = worktree.buildRoots().drop(1)
        val found =
            sequence {
                yieldAll(under(worktree.root, asked).take(1))
                yieldAll(elsewhere.flatMap { under(it, asked) }.sortedByDescending { it.coverage.stamp })
                yieldAll(under(worktree.root, others).take(1))
                yieldAll(elsewhere.flatMap { under(it, others) }.sortedByDescending { it.coverage.stamp })
            }
        return found.firstOrNull(::whole) ?: found.firstOrNull()
    }

    /**
     * Whether every jar the model at [place] names for a library from a repository that its sources compile against is there.
     */
    private fun whole(place: Located): Boolean =
        runCatching {
            val variant = place.coverage.variant
            val described = parseXml(place.directory.resolve("$variant-artifact-libraries.xml")).children("library")
            val compiled = compileNames(place.directory, variant)
            described
                .filter { it.getAttribute("name") in compiled && !it.getAttribute("name").startsWith(LOCAL) }
                .all { library -> library.files("jars").all { Path.of(it).exists() } }
        }
            .getOrDefault(false)

    /** The names of the libraries that sources compile against, from the model of [variant] in [directory]. */
    private fun compileNames(directory: Path, variant: String): Set<String> {
        val names = mutableSetOf<String>()
        parseXml(directory.resolve("$variant-artifact-dependencies.xml")).children("compile").forEach { compile ->
            names += compile.getAttribute("roots").split(',').filter { it.isNotEmpty() }
            compile.descendants("dependency").forEach { names += it.getAttribute("name") }
        }
        return names
    }

    private fun coverage(directory: Path): Coverage? {
        val stamp = directory.resolve(MODEL_MARKER).toFile().lastModified()
        if (stamp == 0L) {
            return null
        }
        coverages.getIfPresent(directory)?.takeIf { it.stamp == stamp }?.let { return it }
        val libraries = runCatching { directory.listDirectoryEntries("*-artifact-libraries.xml") }.getOrNull()?.firstOrNull() ?: return null
        val variant = libraries.fileName.toString().removeSuffix("-artifact-libraries.xml")
        val element = runCatching { parseXml(directory.resolve("$variant.xml")) }.getOrNull() ?: return null
        val covered =
            Coverage(
                stamp = stamp,
                variant = variant,
                main = element.sources("sourceProviders"),
                test = element.sources("testSourceProviders"),
                unit = element.sources("testSourceProviders") { it.getAttribute("unitTest") == "true" },
                instrumented = element.sources("testSourceProviders") { it.getAttribute("androidTest") == "true" },
                fixtures = element.sources("testFixturesSourceProviders"),
                outputs = element.children("artifact").flatMap { it.files("classOutputs") },
                manifests = element.listed("sourceProviders", "manifests"),
                resources = element.children("sourceProviders").flatMap { it.children("sourceProvider") }.flatMap { it.files("resDirectories") },
                generated = element.children("artifact").flatMap { it.files("generatedResourceFolders") },
            )
        coverages.put(directory, covered)
        return covered
    }

    private fun Element.sources(providers: String, among: (Element) -> Boolean = { true }): List<String> =
        listed(providers, "javaDirectories", among)

    /** What the source providers under [providers] that are [among] the wanted ones list as [attribute], relative to the module. */
    private fun Element.listed(providers: String, attribute: String, among: (Element) -> Boolean = { true }): List<String> =
        children(providers).flatMap { it.children("sourceProvider") }.filter(among).flatMap { it.files(attribute) }.filter {
            !it.startsWith("/")
        }

    private fun Element.files(name: String): List<String> =
        getAttribute(name).split(':').filter { it.isNotEmpty() }

    private fun parse(place: Located, module: String, project: ProjectWiring?): Model {
        val directory = place.directory
        val variant = place.coverage.variant
        val moduleElement = parseXml(directory.resolve(MODEL_MARKER))
        val compileNames = compileNames(directory, variant)
        val options = moduleElement.children("lintOptions").firstOrNull()
        val variantElement = parseXml(directory.resolve("$variant.xml"))
        val type = moduleElement.getAttribute("type")
        val android = type != "JAVA_LIBRARY"
        val described = parseXml(directory.resolve("$variant-artifact-libraries.xml")).children("library")
        val compiled = described.filter { it.getAttribute("name") in compileNames }
        val artifact = variantElement.children("artifact").firstOrNull()
        val desugars = variantElement.children("buildFeatures").any { it.getAttribute("coreLibraryDesugaring") == "true" }
        val ownList = place.kind != SourceKind.UNIT_TESTS && place.kind != SourceKind.UNKNOWN_TEST
        val listed = if (ownList) artifact?.files("desugaredMethodsFiles").orEmpty() else emptyList()
        return Model(
            place = place,
            android = android,
            library = type in LIBRARIES,
            boot = moduleElement.files("bootClassPath").map(Path::of),
            libraries =
            compiled.mapNotNull { library ->
                val jars = library.getAttribute("jars")
                val named = library.getAttribute("name")
                val depended = library.getAttribute("project")
                when {
                    jars.isNotEmpty() -> {
                        val listed = library.files("jars").map(Path::of)
                        val there = listed.filter { it.exists() }
                        Jars(there, keyOf(named), localOf(named), there.size < listed.size)
                    }

                    depended.isNotEmpty() -> Dependency(depended.trim(':').replace(':', '/'))

                    else -> null
                }
            },
            checks =
            described
                .mapNotNull { library ->
                    val folder = library.getAttribute("folder")
                    val jar = library.getAttribute("lintJar")
                    if (folder.isEmpty() || jar.isEmpty()) null else Path.of(folder).resolve(jar).takeIf { it.exists() }
                }
                .distinct(),
            compileTarget = moduleElement.getAttribute("compileTarget"),
            manifest =
            if (android) {
                ManifestFacts(
                    packageName = variantElement.getAttribute("package"),
                    minSdk = variantElement.getAttribute("minSdkVersion").substringBefore('.'),
                    targetSdk = variantElement.getAttribute("targetSdkVersion").substringBefore('.'),
                    merged = variantElement.getAttribute("mergedManifest").takeIf { it.isNotEmpty() }?.let { place.root.resolve("$module/$it") },
                    root = place.root,
                    sources = (mainCoverage(place.root, project) ?: place.coverage).manifests.ifEmpty { listOf(MAIN_MANIFEST) },
                )
            } else {
                null
            },
            lint =
            LintOptions(
                disabled = options?.getAttribute("disable").orEmpty().split(',').filter { it.isNotEmpty() },
                warningsAsErrors = options?.getAttribute("warningsAsErrors") == "true",
                checkTestSources = options?.getAttribute("checkTestSources") == "true",
                severities = options?.descendants("severity").orEmpty().associate { it.getAttribute("id") to it.getAttribute("severity") },
                ignoreTestSources = options?.getAttribute("ignoreTestSources") == "true",
                ignoreTestFixtures = options?.getAttribute("ignoreTestFixturesSources") == "true",
            ),
            annotations =
            compiled
                .mapNotNull { library ->
                    val folder = library.getAttribute("folder")
                    val archive = library.getAttribute("externalAnnotations")
                    if (folder.isEmpty() || archive.isEmpty() || library.getAttribute("project").isNotEmpty()) {
                        null
                    } else {
                        Path.of(folder).resolve(archive).takeIf { it.exists() }
                    }
                }
                .distinct(),
            desugaring = DESUGARS_LIBRARY.takeIf { desugars },
            backported =
            if (desugars) {
                listed.ifEmpty { variantElement.files("desugaredMethodsFiles") }.map(Path::of).filter { it.exists() }
            } else {
                emptyList()
            },
        )
    }

    /** The classpath of [model] as the build outputs are now, or [last] when nothing on it was rebuilt. */
    private fun assemble(
        worktree: Worktree,
        project: ProjectWiring?,
        module: String,
        model: Model,
        last: ModuleClasspath?,
        beyond: Beyond?,
    ): ModuleClasspath {
        val place = model.place
        val offered = model.libraries.map { library -> (library as? Dependency)?.let { offer(worktree, place.root, it.module) } }
        val variant = place.coverage.variant
        val stood =
            model.libraries
                .filterIsInstance<Jars>()
                .mapNotNull { library ->
                    library.gone?.takeIf { it.fixtures || it.module != module }?.let { library to stand(worktree, place.root, it, variant) }
                }
                .toMap()
        val here = classOutputs(worktree, worktree.root, module)
        val ownRoot = if (here.isNotEmpty()) worktree.root else place.root
        val outputs = place.coverage.outputs.map(ownRoot.resolve(module)::resolve)
        val mainClasses = here.ifEmpty { classOutputs(worktree, ownRoot, module) }
        val hostTests = beyond?.hostTests
        val suite = beyond?.takeIf { hostTests == null }?.directory?.removePrefix("src/")?.let { variant + it.replaceFirstChar(Char::uppercase) }
        val testClasses =
            when {
                hostTests != null -> hostTests.classes.map(ownRoot::resolve).filter { it.isDirectory() }
                suite != null -> suiteOutputs(outputs, variant, suite)
                place.test -> testOutputs(mainClasses, variant)
                else -> emptyList()
            }
        val own = (mainClasses + outputs.filter { it.exists() } + testClasses).distinct()
        val builds =
            listOf(
                compiled("$ownRoot|$module", declaredOutputs(worktree, ownRoot, module)),
                compiled("$ownRoot|$module|${place.directory}", outputs),
                compiled("$ownRoot|$module|tests", testClasses)
            )
        val compiled = if (testClasses.isEmpty()) builds.max() else builds.filter { it > 0 }.minOrNull() ?: 0
        val written = offered.fold(compiled) { sum, offer -> 31 * sum + (offer?.written ?: 0) }
        val libraries = project?.compile?.libraries.orEmpty()
        val kinds = listOfNotNull("main", "test".takeIf { place.test }, JVM_FIXTURES.takeIf { place.kind == SourceKind.TEST_FIXTURES })
        val synced = beyond?.libraries.orEmpty() + kinds.flatMap { libraries[it].orEmpty() }
        val (fixtures, others) = synced.partition { it.startsWith(FIXTURES) }
        val (projects, files) = others.partition { it.startsWith(PROJECT) }
        val (shipped, jars) = files.partition { it.startsWith(LINT_CHECKS) }
        val checks = (model.checks + shipped.map { Path.of(it.removePrefix(LINT_CHECKS)) }.filter { it.exists() }).distinct()
        val known = model.libraries.filterIsInstance<Dependency>().mapTo(mutableSetOf()) { it.module }
        known += stood.keys.mapNotNull { library -> library.gone?.takeIf { !it.fixtures }?.module }
        val added = projects.mapNotNull(::directory).filter { it !in known && it != module }.distinct()
        val modeled = model.libraries.filterIsInstance<Jars>().mapNotNull { library -> library.local?.takeIf { it.fixtures }?.module }
        val lending =
            fixtures
                .map { it.removePrefix(FIXTURES).trim(':').replace(':', '/') }
                .filter { if (it == module) beyond != null else it !in modeled }
                .distinct()
                .map { stand(worktree, place.root, Local(it, variant.takeIf { _ -> varies(worktree, it) }, true), variant) }
        val lent = lending.flatMap { it.entries }
        val joined = added.map { stand(worktree, worktree.root, Local(it, null, false), variant) }
        val newer = joined.flatMap { it.entries } + lent + jars.map(Path::of).filter { it.exists() }
        val borrowed = lent.maxOfOrNull { it.toFile().lastModified() } ?: 0
        val covered = mainCoverage(place.root, project)
        val main = covered?.main
        val shared = if (place.test && beyond == null) fixtureModels(worktree, module).flatMap { it.fixtures } else emptyList()
        val tests = if (place.test) place.coverage.test + place.coverage.fixtures + shared else emptyList()
        val visible = (main.orEmpty() + place.coverage.main + tests + listOfNotNull(beyond?.directory)).distinct()
        val kind = if (beyond == null) place.kind else SourceKind.UNIT_TESTS
        val held =
            when {
                hostTests != null -> uncompiled(worktree, module, hostTests)
                suite != null -> uncompiled(worktree, module, suite, beyond.directory)
                kind == SourceKind.UNIT_TESTS -> unbuilt(worktree, module, variant, Classes.TESTS, place.coverage.unit)
                kind == SourceKind.TEST_FIXTURES -> unbuilt(worktree, module, variant, Classes.FIXTURES, place.coverage.fixtures)
                else -> null
            }
        val generates = held?.takeIf { it.generated }
        val unbuilt =
            listOfNotNull(
                if (mainClasses.isEmpty()) unbuilt(worktree, module, variant, Classes.MAIN, main.orEmpty() + place.coverage.main) else null,
                held?.takeIf { kind != SourceKind.TEST_FIXTURES && testClasses.isEmpty() }
            ) +
                (stood.values + lending + joined).mapNotNull { it.unbuilt }
        val stale = (stood.values + lending + joined).flatMap { it.stale }.distinct()
        val standing =
            (stood.values + lending + joined).map { listOf(it.entries, it.written) } + stale.map { it to it.toFile().lastModified() } + unbuilt +
                listOfNotNull(generates)
        val entries = newer.toMutableSet()
        model.libraries.zip(offered).forEach { (library, offer) ->
            entries += (library as? Jars)?.let { it.paths + stood[it]?.entries.orEmpty() } ?: checkNotNull(offer).entries
        }
        entries += own
        val classes = ClassListing.of(entries.toList(), clock.instant())
        val stamp =
            listOf(place.stamp, written, borrowed, newer.hashCode(), beyond?.directory, checks.hashCode(), standing.hashCode(), classes.contents)
                .joinToString("|")
        val modelled = place.coverage.takeIf { it.main.isNotEmpty() } ?: covered
        val resources =
            modelled?.resources.orEmpty().map(worktree.root.resolve(module)::resolve) +
                modelled?.generated.orEmpty().map(ownRoot.resolve(module)::resolve)
        if (last?.stamp == stamp) {
            return if (last.classes == classes) last else last.copy(classes = classes)
        }
        val directory = worktree.root.resolve(module)
        val folders =
            TestFolders(
                (place.coverage.unit + listOfNotNull(beyond?.directory)).map(directory::resolve),
                place.coverage.instrumented.map(directory::resolve),
                place.coverage.fixtures.map(directory::resolve),
            )
        val listed = if (place.coverage.main.isEmpty()) outputs else emptyList()
        val named = model.libraries.filterIsInstance<Jars>().filter { directory(it.key) == module }.flatMap { it.paths }
        val itself =
            model.libraries
                .zip(offered)
                .filter { (library, _) -> (library as? Dependency)?.module == module && mainClasses.any { it.name != RESOURCE_CLASSES } }
                .flatMap { (_, offer) -> checkNotNull(offer).entries }
        val unseen = { entry: Path -> if (entry in own) entry.name == RESOURCE_CLASSES && entry !in listed else entry in itself }
        val given = kind == SourceKind.MAIN || (listed + named).any { it.name == RESOURCE_CLASSES }
        val withheld = if (given) emptyList() else entries.filter(unseen)
        return ModuleClasspath(
            module,
            place.test || beyond != null,
            model.android,
            model.boot,
            entries.toList(),
            own,
            model.compileTarget,
            model.manifest,
            model.lint,
            place.directory,
            stamp,
            visible.map(worktree.root.resolve(module)::resolve),
            compiled,
            (known + added).toList(),
            beyond == null,
            checks,
            place.coverage.variant,
            model.library,
            SourceFacts(kind, resources, model.annotations, model.desugaring, model.backported, folders, withheld),
            unbuilt,
            stale,
            generates,
            classes,
        )
    }

    /**
     * What stands for the library [local] is, whose jar is gone, on a classpath read from a model under [root] of the variant
     * [usual]. A project's main classes are what the project offers under [root], else in the worktree. Its test fixtures are
     * what [lend] finds.
     */
    private fun stand(worktree: Worktree, root: Path, local: Local, usual: String): Stood {
        if (!local.fixtures) {
            val offer = listOf(root, worktree.root).distinct().map { offer(worktree, it, local.module) }.firstOrNull { it.entries.isNotEmpty() }
            val sources = mainCoverage(root, wiring(worktree).at(local.module))?.main ?: MAIN_DIRECTORIES
            val lacked = if (offer == null) unbuilt(worktree, local.module, local.variant ?: usual, Classes.MAIN, sources) else null
            return Stood(offer?.entries.orEmpty(), offer?.written ?: 0, emptyList(), lacked)
        }
        val models = fixtureModels(worktree, local.module)
        val sources = models.flatMap { it.fixtures }.ifEmpty { FIXTURE_DIRECTORIES }
        val lent = lend(worktree, local.module, local.variant, models)
        val lacked = if (lent == null) unbuilt(worktree, local.module, local.variant.orEmpty(), Classes.FIXTURES, sources) else null
        val directories = sources.map(worktree.root.resolve(local.module)::resolve).distinct()
        return Stood(lent?.entries.orEmpty(), lent?.written ?: 0, lent?.let { stale(worktree, directories, it) }.orEmpty(), lacked)
    }

    /** Whether [module] compiles a variant at a time, as an Android project does: a sync named a compile task for more than its source sets. */
    private fun varies(worktree: Worktree, module: String): Boolean =
        wiring(worktree).at(module)?.compiles.orEmpty().any { task -> PLAIN_COMPILES.none { task.startsWith(it) } }

    /** The project of the build a lint model calls [name], or null when it is a library from a repository. */
    private fun localOf(name: String): Local? {
        if (!name.startsWith(LOCAL)) {
            return null
        }
        val parts = name.removePrefix(LOCAL).split("::")
        val fixtures = parts.size > 1 && parts.last() == JVM_FIXTURES
        return Local(parts.first().trim(':').replace(':', '/'), parts.drop(1).dropLast(if (fixtures) 1 else 0).firstOrNull(), fixtures)
    }

    /** The lint models that cover the test fixtures of [module], one for each variant, from the worktree first and then the repository's others. */
    private fun fixtureModels(worktree: Worktree, module: String): List<Coverage> {
        val locations = wiring(worktree).at(module)?.compile?.models.orEmpty()
        return worktree
            .buildRoots()
            .flatMap { root -> locations.mapNotNull { location -> coverage(root.resolve(location))?.takeIf { it.fixtures.isNotEmpty() } } }
            .distinctBy { it.variant }
    }

    /**
     * The class directories a build compiled the test fixtures of [module] to, of [variant] or with null of a module without
     * variants: the worktree's, else the most recently built in another worktree. Null when no worktree has built them for
     * that variant.
     *
     * @param models the lint models that cover the fixtures, which say where each variant compiles them to
     */
    private fun lend(worktree: Worktree, module: String, variant: String?, models: List<Coverage>): Lent? {
        val roots = worktree.buildRoots()

        fun at(root: Path): Lent? {
            val model = models.firstOrNull { it.variant == variant } ?: models.firstOrNull()
            val directories =
                if (model == null || variant == null) {
                    fixtureOutputs(mainOutputs(worktree, root, module, variant)).filter {
                        variant == null ||
                            it.any { name -> name.toString() == variant + FIXTURES_SUFFIX }
                    }
                } else {
                    model.outputs.map { root.resolve(module).resolve(renamed(it, model.variant, variant)) }
                }
            val held = directories.filter(::holds)
            if (held.isEmpty()) {
                return null
            }
            val compiled = compiled("$root|$module|$variant|fixtures", held)
            return Lent(held, if (compiled > 0) compiled else held.maxOf { it.toFile().lastModified() }, root)
        }

        return at(roots.first()) ?: roots.drop(1).mapNotNull(::at).maxByOrNull { it.written }
    }

    /**
     * Where a build compiles the main classes of [module] to under [root]: as a main lint model of [variant] says, from
     * whichever worktree has one, since every worktree compiles to the same places, else as [declaredOutputs] finds under [root].
     */
    private fun mainOutputs(worktree: Worktree, root: Path, module: String, variant: String?): List<Path> {
        val locations = wiring(worktree).at(module)?.compile?.models.orEmpty()
        val models =
            worktree
                .buildRoots()
                .flatMap { other -> locations.mapNotNull { location -> coverage(other.resolve(location))?.takeIf { it.main.isNotEmpty() } } }
        val model = models.firstOrNull { it.variant == variant } ?: models.firstOrNull() ?: return declaredOutputs(worktree, root, module)
        val base = root.resolve(module)
        return model.outputs.map { base.resolve(if (variant == null) it else renamed(it, model.variant, variant)) }
    }

    private fun holdsJava(directory: Path): Boolean =
        runCatching {
            Files.find(directory, Int.MAX_VALUE, { file, facts ->
                facts.isRegularFile && file.toString().endsWith(".java")
            }).use { it.findAny().isPresent }
        }
            .getOrDefault(false)

    private fun holds(directory: Path): Boolean =
        runCatching { Files.newDirectoryStream(directory).use { it.iterator().hasNext() } }.getOrDefault(false)

    /**
     * The Kotlin files under [sources], the worktree's directories of a source set whose classes are [lent], that were written
     * after those classes were built and, when another worktree built them, differ from that worktree's copy.
     */
    private fun stale(worktree: Worktree, sources: List<Path>, lent: Lent): List<Path> =
        sources
            .flatMap { directory ->
                val newer =
                    runCatching {
                        Files
                            .find(directory, Int.MAX_VALUE, { file, facts ->
                                facts.isRegularFile && file.toString().endsWith(KOTLIN) && facts.lastModifiedTime().toMillis() > lent.written
                            })
                            .use { it.toList() }
                    }
                newer.getOrDefault(emptyList())
            }
            .filter { file ->
                lent.root == worktree.root ||
                    runCatching { Files.mismatch(file, lent.root.resolve(worktree.root.relativize(file))) != -1L }.getOrDefault(true)
            }
            .sorted()

    /**
     * That the [classes] of [module] are built for [variant] nowhere, with their source directories among [sources], which are
     * relative to the module, and the task the module's sync named that compiles them: the Java compiler's when they hold
     * Java, which runs after the Kotlin compiler's.
     */
    private fun unbuilt(worktree: Worktree, module: String, variant: String, classes: Classes, sources: List<String>): Unbuilt {
        val project = wiring(worktree).at(module)
        val plain = variant.isEmpty() || variant == JVM_MAIN
        val middle = if (plain) classes.jvm else variant + classes.android
        val directories = sources.map(worktree.root.resolve(module)::resolve).filter { it.isDirectory() }.distinct()
        val task =
            (if (directories.any(::holdsJava)) COMPILERS.reversed() else COMPILERS).firstNotNullOfOrNull { compiler ->
                project?.compiles?.firstOrNull { it.equals("compile$middle$compiler", ignoreCase = true) }
            }
        return Unbuilt(
            module,
            if (plain) classes.label else "$variant ${classes.label}",
            directories,
            task?.let { "${project?.path.orEmpty().trimEnd(':')}:$it" },
            project?.build.orEmpty(),
            classes != Classes.MAIN && generates(project, middle),
        )
    }

    /**
     * Whether a sync found a task of [project] that generates sources for the source set its compile tasks call [named]: one
     * named as a task that compiles the source set is, but for the first word of its name.
     */
    private fun generates(project: ProjectWiring?, named: String): Boolean =
        project?.generates.orEmpty().any { task -> COMPILERS.any { task.dropWhile(Char::isLowerCase).equals(named + it, ignoreCase = true) } }

    private fun offer(worktree: Worktree, root: Path, module: String): Offered =
        offers.get("$root|$module") { offered(worktree, root, module) }

    /**
     * The jars the build of [module] under [root] made for the modules that depend on it, unless the module has compiled since,
     * else its class directories.
     */
    private fun offered(worktree: Worktree, root: Path, module: String): Offered {
        val compiled = compiled("$root|$module", declaredOutputs(worktree, root, module))
        for (names in wiring(worktree).at(module)?.offers.orEmpty()) {
            val jars = names.map(root::resolve)
            val written = jars.map { it.toFile().lastModified() }
            if (written.first() == 0L) {
                continue
            }
            if (written.first() < compiled) {
                break
            }
            return Offered(jars.filterIndexed { index, _ -> written[index] != 0L }, written.fold(0L) { sum, at -> 31 * sum + at })
        }
        return Offered(classOutputs(worktree, root, module), compiled)
    }

    /**
     * When Kotlin last compiled into [directories]: the newest module marker, which the compiler rewrites on every run, or 0
     * without one. [key] names the directories, to remember where their markers are for as long as the directories that hold
     * them are not written again. Markers in a directory written a moment ago are looked for each time: another may be added
     * within the same step of the file system's clock, which leaves the directory's time as it was.
     */
    private fun compiled(key: String, directories: List<Path>): Long {
        val holding = directories.map { it.resolve("META-INF") }
        val written = holding.map { it.toFile().lastModified() }
        val known = markers.getIfPresent(key)?.takeIf { it.written == written }?.files ?: marked(key, holding, written)
        return known.maxOfOrNull { it.toFile().lastModified() } ?: 0
    }

    private fun marked(key: String, holding: List<Path>, written: List<Long>): List<Path> {
        val files =
            holding
                .filter { it.isDirectory() }
                .flatMap { directory -> runCatching { directory.listDirectoryEntries("*.kotlin_module") }.getOrDefault(emptyList()) }
        if (files.isNotEmpty() && written.all { it < clock.millis() - SETTLED.toMillis() }) {
            markers.put(key, Marked(files, written))
        }
        return files
    }

    /**
     * Where the build compiled a module's unit tests to, found beside the [main] class directories: for each, the directory
     * named for a unit-test variant where that one is named for [variant], the tests of [variant] itself first. A test file
     * uses what the module's other test files declare, and those are in no model.
     */
    private fun testOutputs(main: List<Path>, variant: String): List<Path> =
        main
            .mapNotNull { output ->
                val at = (0 until output.nameCount).lastOrNull { output.getName(it).toString() == variant } ?: return@mapNotNull null
                val parent = output.root.resolve(output.subpath(0, at))
                val rest = if (at + 1 < output.nameCount) output.subpath(at + 1, output.nameCount).toString() else ""
                runCatching { parent.listDirectoryEntries().map { it.fileName.toString() } }
                    .getOrDefault(emptyList())
                    .filter { it.endsWith(UNIT_TEST) || (variant == JVM_MAIN && it == JVM_TEST) }
                    .sortedBy { if (it.startsWith(variant)) 0 else 1 }
                    .map { tests ->
                        val named =
                            rest
                                .replace(
                                    variant.replaceFirstChar(Char::uppercase),
                                    tests.replaceFirstChar(Char::uppercase)
                                )
                                .replace(variant, tests)
                        if (named.isEmpty()) parent.resolve(tests) else parent.resolve(tests).resolve(named)
                    }
                    .firstOrNull { it.isDirectory() }
            }
            .distinct()

    /**
     * Where a build compiled the source set of a module that its compile tasks call [suite], such as `debugBehaviorTest`, found
     * beside its [main] class directories as the directory named for it in place of [variant].
     */
    private fun suiteOutputs(main: List<Path>, variant: String, suite: String): List<Path> =
        main
            .mapNotNull { output ->
                val at = (0 until output.nameCount).lastOrNull { output.getName(it).toString() == variant } ?: return@mapNotNull null
                val parent = output.root.resolve(output.subpath(0, at)).resolve(suite)
                val rest = if (at + 1 < output.nameCount) renamed(output.subpath(at + 1, output.nameCount).toString(), variant, suite) else null
                (rest?.let(parent::resolve) ?: parent).takeIf { it.isDirectory() }
            }
            .distinct()

    /**
     * That no build has compiled the source set at [directory] of [module], which its compile tasks call [suite], or null when
     * a sync named no task that compiles it. The Java compiler's task comes first: it runs after the Kotlin compiler's and
     * compiles what annotation processing generates.
     */
    private fun uncompiled(worktree: Worktree, module: String, suite: String, directory: String): Unbuilt? {
        val project = wiring(worktree).at(module)
        val task =
            COMPILERS.reversed().firstNotNullOfOrNull { compiler ->
                project?.compiles?.firstOrNull { it.equals("compile$suite$compiler", ignoreCase = true) }
            }
                ?: return null
        val sources = listOf(worktree.root.resolve(module).resolve(directory)).filter { it.isDirectory() }
        return Unbuilt(
            module,
            "$suite classes",
            sources,
            "${project?.path.orEmpty().trimEnd(':')}:$task",
            project?.build.orEmpty(),
            generates(project, suite),
        )
    }

    /** That no build has compiled the [hostTests] of [module]. */
    private fun uncompiled(worktree: Worktree, module: String, hostTests: HostTests): Unbuilt {
        val project = wiring(worktree).at(module)
        val sources = hostTests.sources.map(worktree.root::resolve).filter { it.isDirectory() }
        return Unbuilt(
            module,
            "Android host tests",
            sources,
            "${project?.path.orEmpty().trimEnd(':')}:${hostTests.task}",
            project?.build.orEmpty()
        )
    }

    /**
     * Where a build compiled a module's test fixtures to, found beside its [main] class directories: for each, the directory
     * named for the fixtures of the variant that one is named for, which a JVM module calls `testFixtures`.
     */
    private fun fixtureOutputs(main: List<Path>): List<Path> =
        main
            .mapNotNull { output ->
                (output.nameCount - 1 downTo 1).firstNotNullOfOrNull { at ->
                    val name = output.getName(at).toString()
                    val fixtures = if (name == JVM_MAIN) JVM_FIXTURES else name + FIXTURES_SUFFIX
                    val rest = if (at + 1 < output.nameCount) output.subpath(at + 1, output.nameCount).toString() else null
                    val parent = output.root.resolve(output.subpath(0, at)).resolve(fixtures)
                    listOfNotNull(rest?.let { renamed(it, name, fixtures) }, rest)
                        .map(parent::resolve)
                        .ifEmpty { listOf(parent) }
                        .firstOrNull { it.isDirectory() }
                }
            }
            .distinct()

    private fun classOutputs(worktree: Worktree, root: Path, module: String): List<Path> =
        declaredOutputs(worktree, root, module).filter { it.exists() }

    /** Where the main classes of [module] under [root] are compiled to, from its own lint model when it has one, else as its build says. */
    private fun declaredOutputs(worktree: Worktree, root: Path, module: String): List<Path> {
        val project = wiring(worktree).at(module)
        val main =
            mainCoverage(root, project)
                ?: return project?.classes?.ifEmpty { project.offers.firstOrNull().orEmpty() }.orEmpty().map(root::resolve)
        val base = root.resolve(module)
        return main.outputs.map { base.resolve(it) }
    }

    private fun mainCoverage(root: Path, project: ProjectWiring?): Coverage? =
        project?.compile?.models.orEmpty().firstNotNullOfOrNull { location -> coverage(root.resolve(location))?.takeIf { it.main.isNotEmpty() } }
}

private const val PROJECT = "project:"
private const val FIXTURES = "fixtures:"
private const val FIXTURES_SUFFIX = "TestFixtures"
private const val JVM_FIXTURES = "testFixtures"
private const val LIBRARY = "library:"
private const val DESUGARS_LIBRARY = "full"
private const val LINT_CHECKS = "lint:"
private const val RESOURCE_CLASSES = "R.jar"

/** How a lint model names a library that is a project of the build: this, the project's path, and after two colons the variant. */
private const val LOCAL = ":@@"

/**
 * What a sync calls the library a lint model calls [name]: a project of the build by its path, and one from a repository,
 * which the model names by group, name and version, by its group and name.
 */
private fun keyOf(name: String): String =
    if (name.startsWith(LOCAL)) {
        PROJECT + name.removePrefix(LOCAL).substringBeforeLast("::")
    } else {
        LIBRARY + name.split(':').take(2).joinToString(":")
    }

private fun renamed(path: String, from: String, to: String): String =
    path.replace(from.replaceFirstChar(Char::uppercase), to.replaceFirstChar(Char::uppercase)).replace(from, to)

/** Where a module keeps its main sources and its test fixtures when no lint model says. */
private val MAIN_DIRECTORIES = listOf("src/main/java", "src/main/kotlin")
private val FIXTURE_DIRECTORIES = listOf("src/testFixtures/java", "src/testFixtures/kotlin")

/** What ends the name of a task that compiles a source set: the Kotlin compiler's first, and last the Java compiler's, which runs after it. */
private val COMPILERS = listOf("Kotlin", "Java", "JavaWithJavac")

/** How the names of the tasks that compile a JVM project's source sets begin, which name no variant. */
private val PLAIN_COMPILES = listOf("compileKotlin", "compileJava", "compileTest")
private const val UNIT_TEST = "UnitTest"
private const val JVM_MAIN = "main"
private const val JVM_TEST = "test"
private val MODELED = setOf("main", "test")
private const val TEST_KIND = "test"

/** How long ago a directory must have been written for its time to say that nothing was added to it since. */
private val SETTLED = Duration.ofSeconds(2)

/** The source sets every variant compiles, each with the kind a sync tells the variants' classpaths apart for. */
private val KINDS = mapOf(MAIN_SOURCES to "main", "src/test" to TEST_KIND)

private val LIBRARIES = setOf("LIBRARY", "JAVA_LIBRARY")
