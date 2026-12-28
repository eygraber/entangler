package com.toasttab.entangler.bridge.lint

import com.intellij.openapi.extensions.LoadingOrder
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiElementFinder
import com.intellij.psi.PsiPackage
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.asJava.findFacadeClass
import org.jetbrains.kotlin.asJava.toLightClass
import org.jetbrains.kotlin.fileClasses.javaFileFacadeFqName
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds the classes a file held in memory declares when Java looks a class up by name, ahead of what the project finds. A
 * supertype or an expression's type is resolved by its name, and the project looks names up in its source roots and on its
 * classpath, where a file held in memory is not: a class it declares would be found as the build last compiled it, or not at
 * all in a new file, and a check that follows a class to its supertypes would stop there.
 *
 * One file is served at a time. The caller sets [file] for a run and clears it afterwards, while nothing is being analyzed.
 */
internal class InMemoryClasses private constructor(
    private val project: Project
) : PsiElementFinder() {
    private var declared: Map<String, KtClassOrObject> = emptyMap()

    /** The file whose classes are found, or null for none. Setting it forgets what the project found under the names concerned. */
    var file: KtFile? = null
        set(value) {
            val before = names()
            field = value
            declared = value?.let(::classes).orEmpty()
            forget(before + names())
        }

    override fun findClass(qualifiedName: String, scope: GlobalSearchScope): PsiClass? =
        declared[qualifiedName]?.toLightClass() ?: facade(qualifiedName) ?: synthetic(qualifiedName)

    override fun findClasses(qualifiedName: String, scope: GlobalSearchScope): Array<PsiClass> =
        findClass(qualifiedName, scope)?.let { arrayOf(it) } ?: PsiClass.EMPTY_ARRAY

    override fun getClasses(psiPackage: PsiPackage, scope: GlobalSearchScope): Array<PsiClass> {
        val source = file?.takeIf { it.packageFqName.asString() == psiPackage.qualifiedName } ?: return PsiClass.EMPTY_ARRAY
        val topLevel = source.declarations.filterIsInstance<KtClassOrObject>().mapNotNull { it.toLightClass() }
        return (topLevel + listOfNotNull(source.findFacadeClass())).toTypedArray()
    }

    override fun getClassNames(psiPackage: PsiPackage, scope: GlobalSearchScope): Set<String> =
        getClasses(psiPackage, scope).mapNotNullTo(mutableSetOf()) { it.name }

    /** The class that holds the file's top-level functions and properties, when [qualifiedName] is its name. */
    private fun facade(qualifiedName: String): PsiClass? =
        file?.findFacadeClass()?.takeIf { it.qualifiedName == qualifiedName }

    /** A class the compiler adds inside a declared one, such as an interface's default implementations. */
    private fun synthetic(qualifiedName: String): PsiClass? =
        declared[qualifiedName.substringBeforeLast('.', "")]?.toLightClass()
            ?.findInnerClassByName(qualifiedName.substringAfterLast('.'), false)

    private fun classes(source: KtFile): Map<String, KtClassOrObject> {
        val found = mutableMapOf<String, KtClassOrObject>()

        fun take(declarations: List<Any>) {
            declarations.filterIsInstance<KtClassOrObject>().filter { it !is KtEnumEntry }.forEach { type ->
                type.fqName?.asString()?.let { found.putIfAbsent(it, type) }
                take(type.declarations)
            }
        }
        take(source.declarations)
        return found
    }

    private fun names(): Set<String> =
        declared.keys + listOfNotNull(file?.javaFileFacadeFqName?.asString())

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
