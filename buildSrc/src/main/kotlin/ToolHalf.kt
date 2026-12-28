import org.gradle.api.Project
import org.gradle.api.plugins.BasePluginExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.project

/**
 * Makes the project the tool half of the analyzer module it is nested in: its jar is named after both, and it compiles against
 * that module, whose settings package and contract it shares with the worker at run time, without packaging either.
 */
fun Project.toolHalf() {
    val analyzer = path.substringBeforeLast(':')

    configure<BasePluginExtension> {
        archivesName.set(path.trim(':').replace(':', '-'))
    }

    dependencies {
        "compileOnly"(project(analyzer))

        "testImplementation"(project(analyzer))
        "testImplementation"(testFixtures(project(":analyzer-api")))
    }
}
