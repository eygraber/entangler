import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/** The commit the checkout is at, or an empty string when git or its metadata is missing. */
abstract class HeadCommit : ValueSource<String, HeadCommit.Parameters> {
    interface Parameters : ValueSourceParameters {
        val checkout: DirectoryProperty
    }

    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): String =
        try {
            val output = ByteArrayOutputStream()
            val result =
                exec.exec {
                    commandLine("git", "-C", parameters.checkout.get().asFile.path, "rev-parse", "HEAD")
                    standardOutput = output
                    errorOutput = ByteArrayOutputStream()
                    isIgnoreExitValue = true
                }
            if (result.exitValue == 0) output.toString().trim() else ""
        } catch (_: Exception) {
            ""
        }
}
