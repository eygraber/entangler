import com.diffplug.gradle.spotless.SpotlessExtension
import com.diffplug.spotless.LineEnding
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Formats the project's Kotlin with ktlint, through Spotless: the sources and scripts under `src` and the scripts beside it, in
 * the project's directory and in each of the directories [also] names under it. Lines run up to 145 characters,
 * and no rule set beyond ktlint's own is used.
 */
fun Project.lintKotlin(vararg also: String) {
    pluginManager.apply("com.diffplug.spotless")

    val ktlintVersion = catalog.version("ktlint")
    val directories = listOf("") + also.map { "$it/" }

    configure<SpotlessExtension> {
        lineEndings = LineEnding.UNIX

        kotlin {
            ktlint(ktlintVersion).editorConfigOverride(EDITOR_CONFIG_OVERRIDE)

            target(directories.map { "${it}src/**/*.kt" })
        }

        kotlinGradle {
            ktlint(ktlintVersion).editorConfigOverride(EDITOR_CONFIG_OVERRIDE)

            target(directories.flatMap { listOf("${it}src/**/*.kts", "$it*.kts") })
        }
    }
}

private val EDITOR_CONFIG_OVERRIDE =
    mapOf(
        "max_line_length" to 145,
        "ktlint_ignore_back_ticked_identifier" to "true",
        "ktlint_class_signature_rule_force_multiline_when_parameter_count_greater_or_equal_than" to 1,
        "ktlint_function_signature_body_expression_wrapping" to "always",
        "ktlint_standard_trailing-comma-on-call-site" to "disabled",
        "ktlint_standard_trailing-comma-on-declaration-site" to "disabled",
        "ktlint_standard_discouraged-comment-location" to "disabled",
        "ij_kotlin_packages_to_use_import_on_demand" to "",
        "ktlint_standard_no-unused-imports" to "enabled"
    )
