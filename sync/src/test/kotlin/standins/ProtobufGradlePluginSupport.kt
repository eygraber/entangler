package build.buf.gradle

import org.gradle.api.Task
import java.io.File

/** Stands in for the plugin's name of a protobuf directory in its workspace. */
fun Task.makeMangledRelativizedPathStr(directory: File): String =
    directory.relativeTo(project.projectDir).path.replace('/', '-')
