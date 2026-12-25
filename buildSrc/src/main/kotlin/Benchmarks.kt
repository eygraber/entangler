import kotlinx.benchmark.gradle.BenchmarksExtension
import org.gradle.api.Project
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.allopen.gradle.AllOpenExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

/**
 * Gives the project a `benchmarks` source set, which sees the internal declarations of its main sources, and runs it with
 * kotlinx-benchmark: [warmups] warmup iterations and [iterations] measured ones of [seconds] each, in one fork.
 */
fun Project.benchmarks(warmups: Int, iterations: Int, seconds: Long) {
    pluginManager.apply("org.jetbrains.kotlin.plugin.allopen")
    pluginManager.apply("org.jetbrains.kotlinx.benchmark")

    extensions.getByType<SourceSetContainer>().create("benchmarks")

    configure<KotlinJvmProjectExtension> {
        target.compilations.getByName("benchmarks").associateWith(target.compilations.getByName("main"))
    }

    configure<AllOpenExtension> {
        annotation("org.openjdk.jmh.annotations.State")
    }

    configure<BenchmarksExtension> {
        targets.register("benchmarks")
        configurations.named("main") {
            this.warmups = warmups
            this.iterations = iterations
            iterationTime = seconds
            iterationTimeUnit = "s"
            mode = "avgt"
            outputTimeUnit = "us"
            advanced("jvmForks", 1)
        }
    }

    dependencies {
        "benchmarksImplementation"(catalog.library("kotlinx-benchmark-runtime"))
    }
}
