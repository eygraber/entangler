import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import protokt.v1.gradle.ProtoktExtension

/** Generates Kotlin for the project's protobuf with protokt: message and enum types only. */
fun Project.generateProtobuf() {
    pluginManager.apply("com.toasttab.protokt.v1")

    configure<ProtoktExtension> {
        generate {
            lite()
        }
    }
}
