package com.toasttab.entangler.analyzer.lint.tool

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.ide.common.resources.ResourceItem
import com.android.ide.common.resources.ResourceRepository
import com.android.resources.ResourceType
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Scope

/**
 * Notes which resources a check asked a module's resources for the items of and was given none, and tells the findings such a
 * check then made about code that names one of them.
 *
 * A build's lint task hands a check the module's resource files, and a check that reads them there concludes nothing about a
 * resource whose file it was not handed. A run on one Kotlin file hands it none, so the check asks the module's resources
 * instead, and what it reports after they had nothing to give is not something it read.
 */
internal class Unanswered {
    private data class Asked(
        val detector: Class<*>,
        val type: ResourceType,
        val name: String
    )

    private val asked = mutableSetOf<Asked>()

    /** [resources], noting each resource a check asks them the items of when they have none. */
    fun noting(resources: ResourceRepository): ResourceRepository =
        object : ResourceRepository by resources {
            override fun getResources(namespace: ResourceNamespace, resourceType: ResourceType, resourceName: String): List<ResourceItem> {
                val items = resources.getResources(namespace, resourceType, resourceName)
                if (items.isEmpty()) {
                    asking()?.let { asked += Asked(it, resourceType, resourceName) }
                }
                return items
            }
        }

    /**
     * Whether a finding of [issue] is about a resource its check read nothing of: the issue is one whose check reads resource
     * files when a run has them, and the check asked for the items of one of the resources the finding's code names, which
     * [named] lists, and was given none.
     */
    fun explains(issue: Issue, named: () -> Collection<Pair<ResourceType, String>>): Boolean {
        val implementation = issue.implementation
        if (Scope.RESOURCE_FILE !in implementation.scope || asked.none { it.detector == implementation.detectorClass }) {
            return false
        }
        return named().any { (type, name) -> Asked(implementation.detectorClass, type, name) in asked }
    }

    /** The check on whose behalf the caller runs: the closest detector among its callers. */
    private fun asking(): Class<*>? =
        WALKER.walk { frames -> frames.map { it.declaringClass }.filter(Detector::class.java::isAssignableFrom).findFirst().orElse(null) }
}

private val WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
