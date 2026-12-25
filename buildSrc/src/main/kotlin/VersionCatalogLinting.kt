import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/** Formats the version catalog at [path], under the project's directory, through Spotless. */
fun Project.lintVersionCatalog(path: String) {
    pluginManager.apply("com.diffplug.spotless")

    configure<SpotlessExtension> {
        toml {
            target(path)
            versionCatalog()
        }
    }
}
