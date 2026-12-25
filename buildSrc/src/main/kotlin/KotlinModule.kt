import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

/**
 * Compiles and tests the project's Kotlin as every module of this build does: on the catalog's `java-toolchain` JDK for its
 * `java-target` JVM, with warnings as errors, and with JUnit Jupiter and Truth for tests on the JUnit Platform.
 */
fun Project.kotlinModule() {
    pluginManager.apply("org.jetbrains.kotlin.jvm")

    val bytecode = catalog.version("java-target")

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(catalog.version("java-toolchain").toInt())
        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(bytecode))
            allWarningsAsErrors.set(true)
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(bytecode.toInt())
    }

    dependencies {
        "testImplementation"(catalog.library("junit-jupiter"))
        "testImplementation"(catalog.library("truth"))

        "testRuntimeOnly"(catalog.library("junit-platformLauncher"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        jvmArgs("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED", "--enable-final-field-mutation=ALL-UNNAMED")
    }
}

/** Compiles the main Kotlin sources of each of the [directories] at the root of the build as part of the project's own. */
fun Project.sharedSources(vararg directories: String) {
    configure<KotlinJvmProjectExtension> {
        sourceSets.named("main") {
            directories.forEach { kotlin.srcDir(layout.settingsDirectory.dir("$it/src/main/kotlin")) }
        }
    }
}

/** Lets the project's Kotlin see the internal declarations of the jars in [classpath] whose names begin with [prefix]. */
fun Project.friendOf(classpath: Configuration, prefix: String) {
    configure<KotlinJvmProjectExtension> {
        compilerOptions {
            freeCompilerArgs.addAll(
                classpath.elements.map { jars ->
                    listOf("-Xfriend-paths=" + jars.map { it.asFile }.filter { it.name.startsWith(prefix) }.joinToString(",") { it.path })
                }
            )
        }
    }
}
