/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.analyzer.lint.tool

import com.intellij.openapi.extensions.LoadingOrder
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElementFinder
import com.intellij.psi.PsiPackage
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.asJava.findFacadeClass
import org.jetbrains.kotlin.asJava.toLightClass
import org.jetbrains.kotlin.fileClasses.javaFileFacadeFqName
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.resolve.jvm.KotlinFinderMarker
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds the classes that files held in memory declare when Java looks a class up by name, ahead of what the project finds. A
 * supertype or an expression's type is resolved by its name, and the project looks names up in its source roots and on its
 * classpath, where a file held in memory is not: a class it declares would be found as the build last compiled it, or not at
 * all in a new file, and a check that follows a class to its supertypes would stop there.
 *
 * It is marked as a finder of Kotlin classes, which keeps it from the compiler: the compiler reads Kotlin classes from class
 * files and source, and looks only Java classes up through the project's finders.
 *
 * The files of one run are served at a time. The caller sets [files] for a run and clears them afterwards, while nothing is
 * being analyzed.
 */
internal class InMemoryClasses private constructor(
    private val project: Project
) : PsiElementFinder(),
    KotlinFinderMarker {
    private var declared: Map<String, KtClassOrObject> = emptyMap()
    private var facades: Map<String, KtFile> = emptyMap()

    /** The files whose classes are found. Setting them forgets what the project found under the names concerned. */
    var files: List<KtFile> = emptyList()
        set(value) {
            val before = declared.keys + facades.keys
            field = value
            declared = classes(value)
            facades = value.associateBy { it.javaFileFacadeFqName.asString() }
            forget(before + declared.keys + facades.keys)
        }

    override fun findClass(qualifiedName: String, scope: GlobalSearchScope): PsiClass? =
        declared[qualifiedName]?.toLightClass() ?: facades[qualifiedName]?.findFacadeClass() ?: synthetic(qualifiedName)

    override fun findClasses(qualifiedName: String, scope: GlobalSearchScope): Array<PsiClass> =
        findClass(qualifiedName, scope)?.let { arrayOf(it) } ?: PsiClass.EMPTY_ARRAY

    override fun getClasses(psiPackage: PsiPackage, scope: GlobalSearchScope): Array<PsiClass> =
        files
            .filter { it.packageFqName.asString() == psiPackage.qualifiedName }
            .flatMap { source ->
                source.declarations.filterIsInstance<KtClassOrObject>().mapNotNull { it.toLightClass() } +
                    listOfNotNull(source.findFacadeClass())
            }
            .toTypedArray()

    override fun getClassNames(psiPackage: PsiPackage, scope: GlobalSearchScope): Set<String> =
        getClasses(psiPackage, scope).mapNotNullTo(mutableSetOf()) { it.name }

    /** A class the compiler adds inside a declared one, such as an interface's default implementations. */
    private fun synthetic(qualifiedName: String): PsiClass? =
        declared[qualifiedName.substringBeforeLast('.', "")]
            ?.toLightClass()
            ?.findInnerClassByName(qualifiedName.substringAfterLast('.'), false)

    private fun classes(sources: List<KtFile>): Map<String, KtClassOrObject> {
        val found = mutableMapOf<String, KtClassOrObject>()

        fun take(declarations: List<Any>) {
            declarations.filterIsInstance<KtClassOrObject>().filter { it !is KtEnumEntry }.forEach { type ->
                type.fqName?.asString()?.let { found.putIfAbsent(it, type) }
                take(type.declarations)
            }
        }
        sources.forEach { take(it.declarations) }
        return found
    }

    /**
     * Removes [names], and the classes inside them, from the project's record of the classes it has found by name, which it
     * keeps until a file of the project changes and offers no way to clear. It is reached by field name; a version without the
     * field is reported once.
     */
    private fun forget(names: Set<String>) {
        try {
            val facade = JavaPsiFacade.getInstance(project)
            val byScope = facade.javaClass.getDeclaredField(FOUND_CLASSES).apply { isAccessible = true }.get(facade) as Map<*, *>
            byScope.values.filterIsInstance<MutableMap<*, *>>().forEach { found ->
                found.keys.removeIf { it is String && (it in names || it.substringBeforeLast('.', "") in names) }
            }
        } catch (failure: Exception) {
            if (reported.compareAndSet(false, true)) {
                System.err.println("entangler: classes found by name stay cached between requests: $failure")
            }
        }
    }

    companion object {
        private val reported = AtomicBoolean()

        /** The finder of [project], put ahead of the project's other finders the first time it is asked for. */
        fun of(project: Project): InMemoryClasses {
            val point = EP.getPoint(project)
            return point.extensionList.filterIsInstance<InMemoryClasses>().firstOrNull()
                ?: InMemoryClasses(project).also { point.registerExtension(it, LoadingOrder.FIRST, project) }
        }
    }
}

private const val FOUND_CLASSES = "myClassCache"
