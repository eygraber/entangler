package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Refreshed
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.children
import com.toasttab.entangler.descendants
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.parseXml
import com.toasttab.entangler.sha256
import org.w3c.dom.Element
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executor
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * What lint needs to know from an Android module's manifest.
 *
 * @property merged where the build that wrote the lint model merges the module's manifests to, whether or not it has
 * @property root the checkout that build ran in
 * @property sources the manifests the build merges for the module's main sources, relative to the module, whether or not they exist
 */
internal class ManifestFacts(
    val packageName: String,
    val minSdk: String,
    val targetSdk: String,
    val merged: Path?,
    val root: Path,
    val sources: List<String>,
)

/** Lint settings as the build wrote them into the module's lint model. */
internal class LintOptions(
    val disabled: List<String>,
    val warningsAsErrors: Boolean,
    val checkTestSources: Boolean,
    val severities: Map<String, String>
)

/**
 * What a module's sources compile against, read from the lint model the Android Gradle plugin writes during a build.
 *
 * @property entries dependency classes and the module's own compiled classes, in classpath order
 * @property friends the module's own compiled classes, whose internal declarations its sources may use
 * @property stamp changes whenever the model this was read from changes or a module of the repository on the classpath is rebuilt
 * @property sources the module's source directories whose declarations the sources may use
 * @property compiled when the module's own classes were last compiled, in epoch milliseconds, or 0 when they never were
 * @property uses the other modules of the build on the classpath, by directory
 * @property checks the lint checks the libraries on the classpath ship, which lint runs beside the build's own
 * @property modeled whether a lint model covers the sources. Without one the classpath is the main sources' with what a sync
 * found for the source set
 * @property variant the variant the sources compile for, as the build names it
 * @property library whether the build makes a library of the module, and not an application or another module that is built
 * into one
 */
internal class ModuleClasspath(
    val module: String,
    val test: Boolean,
    val android: Boolean,
    val boot: List<Path>,
    val entries: List<Path>,
    val friends: List<Path>,
    val compileTarget: String,
    val manifest: ManifestFacts?,
    val lint: LintOptions,
    val origin: Path,
    val stamp: String,
    val sources: List<Path>,
    val compiled: Long,
    val uses: List<String>,
    val modeled: Boolean,
    val checks: List<Path>,
    val variant: String,
    val library: Boolean,
) {
    /** Names everything a compiler session for this classpath is built from. Equal for worktrees that share build outputs. */
    val identity: String = sha256(listOf(stamp, module, test, android, compileTarget, boot, entries, friends).joinToString("|"))

    /** This classpath as the sources have it for [variant], which compiles against [entries] where this one's variant does against its own. */
    fun of(variant: String, entries: List<Path>): ModuleClasspath =
        ModuleClasspath(
            module,
            test,
            android,
            boot,
            entries,
            friends,
            compileTarget,
            manifest,
            lint,
            origin,
            "$stamp|$variant|${entries.hashCode()}",
            sources,
            compiled,
            uses,
            modeled,
            checks,
            variant,
            library,
        )
}

/**
 * Finds the lint model that covers a source set, in the session worktree or a donor, and turns it into a classpath.
 *
 * Each model the build writes names the source directories it covers, so which source sets exist and which are tests comes from
 * the models. [find] answers from what it last saw. When that is older than [fresh] it then looks again on [refresher], so
 * the first request after a build may still get the classpath from before it.
 *
 * @param layout how long where a module compiles to is remembered, which a build changes only when its plugins or variants do
 * @param wiring where each module's build writes its lint models and what it builds for the modules that depend on it
 */
internal class ModuleModels(
    fresh: Duration,
    layout: Duration,
    refresher: Executor,
    private val preferred: (Worktree) -> List<String>,
    private val wiring: (Worktree) -> Wiring
) {
    private sealed interface Library

    /** A library whose jars the model names: one from a repository or a project of the build, named by [key] as a sync names it. */
    private class Jars(
        val paths: List<Path>,
        val key: String
    ) : Library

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
    )

    /**
     * What one lint model is for: the source directories it covers, relative to its module, by kind, and where the build puts
     * their classes.
     */
    private class Coverage(
        val stamp: Long,
        val variant: String,
        val main: List<String>,
        val test: List<String>,
        val fixtures: List<String>,
        val outputs: List<String>,
        val manifests: List<String>,
    ) {
        /** Whether [sources] are test sources in this model, or null when it does not cover them. */
        fun test(sources: String): Boolean? =
            when {
                main.any { it.under(sources) } || fixtures.any { it.under(sources) } -> false
                test.any { it.under(sources) } -> true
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

    /** A lint model under the checkout at [root] that covers a source set, as test sources or not. */
    private class Located(
        val root: Path,
        val directory: Path,
        val coverage: Coverage,
        val test: Boolean
    ) {
        val stamp = "$directory:${coverage.stamp}"
    }

    /** A source set no lint model covers: its [directory] relative to the module, and what a sync found it compiles against. */
    private class Beyond(
        val directory: String,
        val libraries: List<String>
    )

    private data class Sources(
        val worktree: Worktree,
        val module: String,
        val directory: String,
        val variant: String?
    )

    /** What a look found, and the [wiring] the worktree had then. */
    private class Resolved(
        val model: Model?,
        val classpath: ModuleClasspath?,
        val wiring: Wiring
    )

    private val resolved = Refreshed<Sources, Resolved>(fresh, UNUSED, refresher, ::monotonic, ::look)
    private val coverages = Caffeine.newBuilder().expireAfterAccess(UNUSED).build<Path, Coverage>()
    private val offers = Fresh<String, Offered>(fresh)
    private val declared = Caffeine.newBuilder().expireAfterWrite(layout).build<String, List<Path>>()
    private val markers = Caffeine.newBuilder().expireAfterWrite(layout).build<String, List<Path>>()

    /**
     * The classpath that [sources] of [module] compile against, or null when no worktree has built a model that covers them.
     * That there is none is looked up each time: a build takes its models away while it writes them again, and remembering
     * the moment without one would leave the sources unchecked until the next request.
     *
     * @param sources a source set's directory relative to the module, such as `src/testFixtures`
     */
    fun find(worktree: Worktree, module: String, sources: String): ModuleClasspath? =
        find(worktree, module, sources, null)

    private fun find(worktree: Worktree, module: String, sources: String, variant: String?): ModuleClasspath? =
        seen(Sources(worktree, module, sources, variant)).classpath

    /**
     * What was last seen of [sources], looked at again now when that held no classpath or the worktree's wiring has changed
     * since, as a sync changes it: what the sync found the sources to compile against is then part of the answer at once.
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
     * The classpath [sources] compile against for [variant], another one than the usual: the usual variant's without what a sync
     * found only that one to compile against, and with what it found only [variant] to. Null when the sync found nothing that
     * tells the two apart, when [sources] are neither the main sources nor the unit tests, which every variant compiles, when
     * the usual classpath is not that of a lint model of the variant the sync told the others apart from, or when a jar only
     * [variant] compiles against is gone.
     */
    fun of(worktree: Worktree, module: String, sources: String, variant: String): ModuleClasspath? {
        val kind = KINDS[sources] ?: return null
        val found = seen(Sources(worktree, module, sources, null))
        val model = found.model ?: return null
        val usual = found.classpath?.takeIf { it.modeled && it.test == (kind == TEST_KIND) } ?: return null
        val apart = found.wiring.at(module)?.lint?.apart?.takeIf { it.from.equals(usual.variant, ignoreCase = true) } ?: return null
        val difference = apart.kinds[kind]?.entries?.firstOrNull { it.key.equals(variant, ignoreCase = true) }?.value ?: return null
        val lacked = difference.lacks.toSet()
        val removed = difference.lacks.mapNotNullTo(mutableSetOf(), ::jar)
        model.libraries.forEach { library ->
            when (library) {
                is Jars -> if (library.key in lacked) {
                    removed += library.paths
                }

                is Dependency -> if ("$PROJECT:${library.module.replace('/', ':')}" in lacked) {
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
        return usual.of(variant, (gained + usual.entries.filter { it !in removed }).distinct())
    }

    /** The jar a line of a sync's report is, or null when the line is none. */
    private fun jar(reported: String): Path? =
        reported.takeIf { it.startsWith('/') }?.let(Path::of)

    /** The directory of the project of the build a line of a sync's report names, or null when it names none. */
    private fun directory(reported: String): String? =
        reported.takeIf { it.startsWith(PROJECT) }?.removePrefix(PROJECT)?.trim(':')?.replace(':', '/')

    /** The model that covers [sources] now and its classpath with what has been rebuilt since [known] was read. */
    private fun look(sources: Sources, known: Resolved?): Resolved {
        val wired = wiring(sources.worktree)
        val project = wired.at(sources.module)
        val covering = locate(sources, project, sources.directory)
        val beyond = if (covering == null) beyond(sources, project) else null
        val place = covering ?: beyond?.let { locate(sources, project, MAIN_SOURCES) }
        val model = place?.let { known?.model?.takeIf { last -> last.place.stamp == it.stamp } ?: parse(it, sources.module, project) }
        return Resolved(model, model?.let { assemble(sources.worktree, project, sources.module, it, known?.classpath, beyond) }, wired)
    }

    /** What a sync found that [sources] compile against, when they are a source set no lint model is written for. */
    private fun beyond(sources: Sources, project: ProjectWiring?): Beyond? {
        val name = sources.directory.removePrefix("src/")
        val libraries = project?.lint?.libraries.orEmpty()
        return libraries.entries.firstOrNull { (kind, _) ->
            kind !in MODELED && name.startsWith(kind)
        }?.let { Beyond(sources.directory, it.value) }
    }

    /**
     * The model that covers [directory] of the module of [sources], which is [project], in its worktree, else the one most
     * recently written in another checkout. A model of the variant the sources are wanted for comes first, then one of the usual
     * variant.
     */
    private fun locate(sources: Sources, project: ProjectWiring?, directory: String): Located? {
        val worktree = sources.worktree
        val written = project?.lint?.models ?: return null
        val asked = written.filter { location -> sources.variant?.let { location.contains(it, ignoreCase = true) } == true }
        val others = written - asked.toSet()

        fun under(root: Path, locations: List<String>): List<Located> =
            locations.mapNotNull { location ->
                val place = root.resolve(location)
                coverage(place)?.let { covered -> covered.test(directory)?.let { Located(root, place, covered, it) } }
            }
        val elsewhere = worktree.buildRoots().drop(1)
        return under(worktree.root, asked).firstOrNull()
            ?: elsewhere.flatMap { under(it, asked) }.maxByOrNull { it.coverage.stamp }
            ?: under(worktree.root, others).firstOrNull()
            ?: elsewhere.flatMap { under(it, others) }.maxByOrNull { it.coverage.stamp }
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
                fixtures = element.sources("testFixturesSourceProviders"),
                outputs = element.children("artifact").flatMap { it.getAttribute("classOutputs").split(':') }.filter { it.isNotEmpty() },
                manifests = element.listed("sourceProviders", "manifests"),
            )
        coverages.put(directory, covered)
        return covered
    }

    private fun Element.sources(providers: String): List<String> =
        listed(providers, "javaDirectories")

    /** What the source providers under [providers] list as [attribute], relative to the module. */
    private fun Element.listed(providers: String, attribute: String): List<String> =
        children(providers).flatMap { it.children("sourceProvider") }.flatMap { it.getAttribute(attribute).split(':') }.filter {
            it.isNotEmpty() &&
                !it.startsWith("/")
        }

    private fun parse(place: Located, module: String, project: ProjectWiring?): Model {
        val directory = place.directory
        val variant = place.coverage.variant
        val moduleElement = parseXml(directory.resolve(MODEL_MARKER))
        val compileNames = mutableSetOf<String>()
        parseXml(directory.resolve("$variant-artifact-dependencies.xml")).children("compile").forEach { compile ->
            compileNames += compile.getAttribute("roots").split(',').filter { it.isNotEmpty() }
            compile.descendants("dependency").forEach { compileNames += it.getAttribute("name") }
        }
        val options = moduleElement.children("lintOptions").firstOrNull()
        val variantElement = parseXml(directory.resolve("$variant.xml"))
        val type = moduleElement.getAttribute("type")
        val android = type != "JAVA_LIBRARY"
        val described = parseXml(directory.resolve("$variant-artifact-libraries.xml")).children("library")
        return Model(
            place = place,
            android = android,
            library = type in LIBRARIES,
            boot = moduleElement.getAttribute("bootClassPath").split(':').filter { it.isNotEmpty() }.map(Path::of),
            libraries =
            described.filter {
                it.getAttribute("name") in
                    compileNames
            }.mapNotNull { library ->
                val jars = library.getAttribute("jars")
                val named = library.getAttribute("name")
                val project = library.getAttribute("project")
                when {
                    jars.isNotEmpty() -> Jars(jars.split(':').filter { it.isNotEmpty() }.map(Path::of).filter { it.exists() }, keyOf(named))
                    project.isNotEmpty() -> Dependency(project.trim(':').replace(':', '/'))
                    else -> null
                }
            },
            checks =
            described.mapNotNull { library ->
                val folder = library.getAttribute("folder")
                val jar = library.getAttribute("lintJar")
                if (folder.isEmpty() || jar.isEmpty()) null else Path.of(folder).resolve(jar).takeIf { it.exists() }
            }.distinct(),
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
            ),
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
        val here = classOutputs(worktree, worktree.root, module)
        val ownRoot = if (here.isNotEmpty()) worktree.root else place.root
        val outputs = place.coverage.outputs.map(ownRoot.resolve(module)::resolve)
        val mainClasses = here.ifEmpty { classOutputs(worktree, ownRoot, module) }
        val testClasses = if (place.test && beyond == null) testOutputs(mainClasses, place.coverage.variant) else emptyList()
        val own = (mainClasses + outputs.filter { it.exists() } + testClasses).distinct()
        val builds =
            listOf(
                compiled("$ownRoot|$module", declaredOutputs(worktree, ownRoot, module)),
                compiled("$ownRoot|$module|${place.directory}", outputs),
                compiled("$ownRoot|$module|tests", testClasses)
            )
        val compiled = if (testClasses.isEmpty()) builds.max() else builds.filter { it > 0 }.minOrNull() ?: 0
        val written = offered.fold(compiled) { sum, offer -> 31 * sum + (offer?.written ?: 0) }
        val libraries = project?.lint?.libraries.orEmpty()
        val synced = beyond?.libraries.orEmpty() + libraries["main"].orEmpty() + if (place.test) libraries["test"].orEmpty() else emptyList()
        val (projects, files) = synced.partition { it.startsWith(PROJECT) }
        val (shipped, jars) = files.partition { it.startsWith(LINT_CHECKS) }
        val checks = (model.checks + shipped.map { Path.of(it.removePrefix(LINT_CHECKS)) }.filter { it.exists() }).distinct()
        val known = model.libraries.filterIsInstance<Dependency>().mapTo(mutableSetOf()) { it.module }
        val added = projects.map { it.removePrefix(PROJECT).trim(':').replace(':', '/') }.filter { it !in known && it != module }.distinct()
        val newer = added.flatMap { offer(worktree, worktree.root, it).entries } + jars.map(Path::of).filter { it.exists() }
        val stamp = "${place.stamp}|$written|${newer.hashCode()}|${beyond?.directory}|${checks.hashCode()}"
        val main = mainCoverage(place.root, project)?.main
        val tests = if (place.test) place.coverage.test + place.coverage.fixtures else emptyList()
        val visible = (main.orEmpty() + place.coverage.main + tests + listOfNotNull(beyond?.directory)).distinct()
        if (last?.stamp == stamp) {
            return last
        }
        val entries = newer.toMutableSet()
        model.libraries.zip(offered).forEach { (library, offer) ->
            entries += (library as? Jars)?.paths ?: offer!!.entries
        }
        entries += own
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
        )
    }

    private fun offer(worktree: Worktree, root: Path, module: String): Offered =
        offers.get("$root|$module") { offered(worktree, root, module) }

    /**
     * The jars the build of [module] under [root] made for the modules that depend on it, unless the module has compiled since,
     * else its class directories. An analyzer opens a jar once and lists a class directory on every lookup into it.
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
     * without one. [key] names the directories, to remember where their markers are.
     */
    private fun compiled(key: String, directories: List<Path>): Long {
        val known =
            markers.getIfPresent(key) ?: directories
                .map { it.resolve("META-INF") }
                .filter { it.isDirectory() }
                .flatMap { directory -> runCatching { directory.listDirectoryEntries("*.kotlin_module") }.getOrDefault(emptyList()) }
                .also {
                    if (it.isNotEmpty()) {
                        markers.put(key, it)
                    }
                }
        return known.maxOfOrNull { it.toFile().lastModified() } ?: 0
    }

    /**
     * Where the build compiled a module's unit tests to, found beside the [main] class directories: for each, the directory
     * named for a unit-test variant where that one is named for [variant], the tests of [variant] itself first. A test file
     * uses what the module's other test files declare, and those are in no model.
     */
    private fun testOutputs(main: List<Path>, variant: String): List<Path> =
        main.mapNotNull { output ->
            val at = (0 until output.nameCount).lastOrNull { output.getName(it).toString() == variant } ?: return@mapNotNull null
            val parent = output.root.resolve(output.subpath(0, at))
            val rest = if (at + 1 < output.nameCount) output.subpath(at + 1, output.nameCount).toString() else ""
            runCatching { parent.listDirectoryEntries().map { it.fileName.toString() } }.getOrDefault(emptyList())
                .filter { it.endsWith(UNIT_TEST) || (variant == JVM_MAIN && it == JVM_TEST) }
                .sortedBy { if (it.startsWith(variant)) 0 else 1 }
                .map { tests ->
                    val named = rest.replace(
                        variant.replaceFirstChar(Char::uppercase),
                        tests.replaceFirstChar(Char::uppercase)
                    ).replace(variant, tests)
                    if (named.isEmpty()) parent.resolve(tests) else parent.resolve(tests).resolve(named)
                }
                .firstOrNull { it.isDirectory() }
        }.distinct()

    /** The compiled main classes of [module] under [root] that exist now. */
    private fun classOutputs(worktree: Worktree, root: Path, module: String): List<Path> =
        declaredOutputs(worktree, root, module).filter { it.exists() }

    /** Where the main classes of [module] under [root] are compiled to, from its own lint model when it has one, else as its build says. */
    private fun declaredOutputs(worktree: Worktree, root: Path, module: String): List<Path> {
        val key = "$root|$module"
        declared.getIfPresent(key)?.let { return it }
        val project = wiring(worktree).at(module)
        val main =
            mainCoverage(root, project)
                ?: return (project?.classes?.ifEmpty { project.offers.firstOrNull().orEmpty() }).orEmpty().map(root::resolve)
        val base = root.resolve(module)
        return main.outputs.map { base.resolve(it) }.also { declared.put(key, it) }
    }

    /** The first lint model of [project] under [root] that covers main sources. */
    private fun mainCoverage(root: Path, project: ProjectWiring?): Coverage? =
        project?.lint?.models.orEmpty().firstNotNullOfOrNull { location -> coverage(root.resolve(location))?.takeIf { it.main.isNotEmpty() } }
}

private const val PROJECT = "project:"
private const val LIBRARY = "library:"
private const val LINT_CHECKS = "lint:"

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

/** A project's main source set, relative to the project. */
internal const val MAIN_SOURCES = "src/main"
private const val UNIT_TEST = "UnitTest"
private const val JVM_MAIN = "main"
private const val JVM_TEST = "test"
private val MODELED = setOf("main", "test")
private const val TEST_KIND = "test"

/** The source sets every variant compiles, each with the kind a sync tells the variants' classpaths apart for. */
private val KINDS = mapOf(MAIN_SOURCES to "main", "src/test" to TEST_KIND)

/** A module's main manifest where a lint model names none, relative to the module. */
internal const val MAIN_MANIFEST = "$MAIN_SOURCES/AndroidManifest.xml"

/** The kinds of module a lint model names that the build makes a library of. */
private val LIBRARIES = setOf("LIBRARY", "JAVA_LIBRARY")
