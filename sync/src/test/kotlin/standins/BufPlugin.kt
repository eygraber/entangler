package build.buf.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import java.io.File

/**
 * Stands in for the buf plugin's lint task. Its properties are `internal`, as the plugin's are, so each getter carries the name
 * of this module after a dollar sign.
 */
abstract class LintTask : DefaultTask() {
    internal abstract val bufExecutable: ConfigurableFileCollection
    internal abstract val bufConfigFile: Property<File>
    internal abstract val hasWorkspace: Property<Boolean>
    internal abstract val hasProtobufGradlePlugin: Property<Boolean>
    internal abstract val v1SyntaxOnly: Property<Boolean>
    internal abstract val candidateProtoDirs: ConfigurableFileCollection
}

/** Stands in for the task that writes the workspace the plugin sets up beside the protobuf plugin. */
abstract class WriteWorkspaceYamlTask : DefaultTask() {
    internal abstract val candidateProtoDirs: ConfigurableFileCollection
}

/** Stands in for the plugin's generator of a workspace's `buf.yaml`. */
class BufYamlGenerator {
    fun generate(config: File?, modules: List<String>): String =
        "rules of ${config?.name}\n" + modules.joinToString("") { "module $it\n" }
}
