import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration

/** A configuration named [name] that resolves to the buf executable of the catalog's version for this machine. */
fun Project.bufExecutable(name: String): Configuration {
    val system = System.getProperty("os.name").lowercase()
    val platform =
        when {
            system.startsWith("mac") -> "osx"
            system.startsWith("windows") -> "windows"
            else -> "linux"
        }
    val chip = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "aarch_64" else "x86_64"
    val configuration = configurations.create(name) { isCanBeConsumed = false }
    dependencies.add(name, "build.buf:buf:${catalog.version("buf")}:$platform-$chip@exe")
    return configuration
}
