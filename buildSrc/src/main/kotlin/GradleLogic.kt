import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

/**
 * Compiles the project's Kotlin to run inside the Gradle of a build this one does not own: against the Gradle API, for the
 * catalog's `gradle-jvm` JVM and with no more of Kotlin's library than its `gradle-kotlin` version has. That Gradle supplies the
 * library, so the project's jar carries none. Tests can build projects in their own JVM, which Gradle does by defining classes
 * in `java.lang`.
 */
fun Project.gradleLogic() {
    bytecode(catalog.version("gradle-jvm"))

    configure<KotlinJvmProjectExtension> {
        compilerOptions {
            apiVersion.set(KotlinVersion.fromVersion(catalog.version("gradle-kotlin")))
        }
    }

    dependencies {
        "compileOnly"(gradleApi())

        "testImplementation"(gradleApi())
    }

    testJvm("--add-opens=java.base/java.lang=ALL-UNNAMED")
}
