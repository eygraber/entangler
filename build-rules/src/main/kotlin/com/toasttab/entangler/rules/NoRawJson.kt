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

package com.toasttab.entangler.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Reports code that picks a kotlinx.serialization JSON tree apart or builds one by hand. Carrying a tree is not reported:
 * naming a tree type as the type of a declaration or a type argument, passing a tree along, and converting between a tree and
 * a `@Serializable` class with `decodeFromJsonElement` or `encodeToJsonElement`. Nor is `JsonNull`, `JsonObject(emptyMap())` or
 * `JsonArray(emptyList())` as the default of a parameter or the initializer of a property.
 *
 * Reported, by what the file imports from `kotlinx.serialization.json` or names in full:
 * - a reader: `jsonObject`, `jsonArray`, `jsonPrimitive`, `jsonNull`, `contentOrNull`, and `int`, `long`, `double`, `float`,
 *   `boolean` and their `OrNull` forms
 * - `is`, `as`, `as?` and a `when` branch against a tree type
 * - a call of `JsonObject`, `JsonArray` or `JsonPrimitive`, and `JsonNull` as a value
 * - `buildJsonObject`, `buildJsonArray` and the `put` and `add` functions of their builders
 * - a call of `parseToJsonElement`
 * - an index into, a `for` over, or a collection member of a name or `this` that an enclosing declaration of the file gives a
 *   tree type
 *
 * The rule resolves no types. It does not see a member read from a tree whose type is inferred or declared in another file,
 * from the implicit receiver, or from a call's result, and it does not see a tree's serializer passed to a decoder.
 */
class NoRawJson(
    config: Config
) : Rule(config, "A JSON tree is carried, or converted to and from a @Serializable class. It is not picked apart or built by hand.") {
    private var imported = emptyMap<String, String>()
    private var named = emptySet<String>()

    override fun visitKtFile(file: KtFile) {
        imported = file.importDirectives.flatMap(::names).toMap()
        named = file.importDirectives.filterNot { it.isAllUnder }.mapNotNull { it.importedName?.asString() }.toSet()
        super.visitKtFile(file)
    }

    override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
        super.visitSimpleNameExpression(expression)
        if (expression.parents.any { it is KtImportDirective || it is KtPackageDirective || it is KtUserType }) {
            return
        }
        val name = expression.getReferencedName()
        val call = (expression.parent as? KtCallExpression)?.takeIf { it.calleeExpression === expression }
        val use = call ?: expression
        val selected = selected(use)
        val receiver = receiver(use)
        val known =
            when {
                receiver?.text == PACKAGE -> name.takeIf { it in TYPES || it in BUILDERS }
                selected -> imported[name]?.takeIf { it in READERS || it in FILLERS }
                else -> imported[name]
            }
        val filled = known in FILLERS && (known !in SHORT || building(expression) || (name in named && !selected))
        when {
            name == PARSE && call != null -> found(call, "$PARSE reads text as a tree.", TYPED)
            known == null -> member(name, use, receiver)
            known in READERS && (selected || name in named) -> found(use, "$known reads into a JSON tree.", DECODE)
            known in BUILDERS || filled -> found(use, "$known builds a JSON tree by hand.", ENCODE)
            defaults(use) -> Unit
            known == NULL && !receives(expression) -> found(expression, "$NULL as a value is $NODE", ABSENT)
            known in NODES && call != null -> found(call, "$known(...) builds a JSON tree by hand.", ENCODE)
        }
    }

    override fun visitIsExpression(expression: KtIsExpression) {
        super.visitIsExpression(expression)
        checked(expression, expression.typeReference)
    }

    override fun visitBinaryWithTypeRHSExpression(expression: KtBinaryExpressionWithTypeRHS) {
        super.visitBinaryWithTypeRHSExpression(expression)
        checked(expression, expression.right)
    }

    override fun visitWhenConditionIsPattern(condition: KtWhenConditionIsPattern) {
        super.visitWhenConditionIsPattern(condition)
        checked(condition, condition.typeReference)
    }

    override fun visitArrayAccessExpression(expression: KtArrayAccessExpression) {
        super.visitArrayAccessExpression(expression)
        if (expression.arrayExpression?.let(::tree) == true) {
            found(expression, "An index reads into a JSON tree.", DECODE)
        }
    }

    override fun visitForExpression(expression: KtForExpression) {
        super.visitForExpression(expression)
        val range = expression.loopRange
        if (range != null && tree(range)) {
            found(range, "A loop reads into a JSON tree.", DECODE)
        }
    }

    /** The names an import gives the library's tree types and functions in the file, each with the name it has in the library. */
    private fun names(directive: KtImportDirective): List<Pair<String, String>> {
        val name = directive.importedFqName?.asString() ?: return emptyList()
        val short = name.substringAfterLast('.')
        return when {
            directive.isAllUnder && name == PACKAGE -> LIBRARY.map { it to it }
            name == "$PACKAGE.$short" && short in LIBRARY -> listOf((directive.aliasName ?: short) to short)
            else -> emptyList()
        }
    }

    private fun checked(element: KtElement, type: KtTypeReference?) {
        val name = type?.let(::type) ?: return
        found(element, "A check or cast to $name reads into a JSON tree.", DECODE)
    }

    /** The tree type [reference] names, itself or as nullable, and not as an argument of another type. */
    private fun type(reference: KtTypeReference): String? {
        val element = reference.typeElement
        val user = (element as? KtNullableType)?.innerType as? KtUserType ?: element as? KtUserType ?: return null
        val name = user.referencedName ?: return null
        val full = user.qualifier != null
        return if (full) name.takeIf { user.text == "$PACKAGE.$name" && it in TYPES } else imported[name]?.takeIf { it in TYPES }
    }

    private fun member(name: String, use: KtExpression, receiver: KtExpression?) {
        if (name in MEMBERS && receiver != null && tree(receiver)) {
            found(use, "$name reads into a JSON tree.", DECODE)
        }
    }

    /** Whether [expression] is a name or `this` that an enclosing declaration of the file gives a tree type. */
    private fun tree(expression: KtExpression): Boolean =
        when (expression) {
            is KtThisExpression -> expression.getLabelName() == null && extended(expression)?.let(::type) != null
            is KtSimpleNameExpression -> !selected(expression) && declared(expression)?.let(::type) != null
            else -> false
        }

    private fun extended(expression: KtThisExpression): KtTypeReference? =
        when (val owner = expression.parents.firstOrNull { it is KtNamedFunction || it is KtProperty || it is KtClassOrObject }) {
            is KtNamedFunction -> owner.receiverTypeReference
            is KtProperty -> owner.receiverTypeReference
            else -> null
        }

    /** The type the nearest enclosing declaration of [expression]'s name states, or null when it states none. */
    private fun declared(expression: KtSimpleNameExpression): KtTypeReference? {
        val name = expression.getReferencedName()
        val before = { property: KtProperty -> property.name == name && property.textOffset < expression.textOffset }
        val declaration =
            expression.parents.firstNotNullOfOrNull { scope ->
                when (scope) {
                    is KtFunction -> scope.valueParameters.firstOrNull { it.name == name }
                    is KtBlockExpression -> scope.statements.filterIsInstance<KtProperty>().lastOrNull(before)
                    is KtClassOrObject -> members(scope).firstOrNull { it.name == name }
                    is KtFile -> scope.declarations.filterIsInstance<KtProperty>().firstOrNull { it.name == name }
                    else -> null
                }
            }
        return declaration?.typeReference
    }

    private fun members(owner: KtClassOrObject): List<KtCallableDeclaration> =
        owner.primaryConstructorParameters + owner.declarations.filterIsInstance<KtProperty>()

    /** Whether [expression] is what a qualified expression or a callable reference selects from its receiver. */
    private fun selected(expression: KtExpression): Boolean =
        when (val parent = expression.parent) {
            is KtQualifiedExpression -> parent.selectorExpression === expression
            is KtCallableReferenceExpression -> parent.callableReference === expression
            else -> false
        }

    private fun receiver(expression: KtExpression): KtExpression? =
        when (val parent = expression.parent) {
            is KtQualifiedExpression -> parent.receiverExpression.takeIf { parent.selectorExpression === expression }
            else -> null
        }

    private fun receives(expression: KtExpression): Boolean =
        when (val parent = expression.parent) {
            is KtQualifiedExpression -> parent.receiverExpression === expression
            is KtCallableReferenceExpression -> parent.receiverExpression === expression
            else -> false
        }

    /** Whether [expression] is the null node or an empty one that a parameter or a property has when it is given none. */
    private fun defaults(expression: KtExpression): Boolean {
        val parent = expression.parent
        val empty = expression !is KtCallExpression || expression.valueArguments.singleOrNull()?.text in EMPTY
        val default = (parent as? KtParameter)?.defaultValue === expression || (parent as? KtProperty)?.initializer === expression
        return empty && default
    }

    /** Whether [expression] is inside a call of one of the library's builders. */
    private fun building(expression: KtExpression): Boolean =
        expression.parents.filterIsInstance<KtCallExpression>().any { imported[it.calleeExpression?.text.orEmpty()] in NESTS }

    private fun found(element: KtElement, message: String, instead: String) {
        report(Finding(Entity.from(element), "$message $instead"))
    }
}

private const val PARSE = "parseToJsonElement"

private const val PACKAGE = "kotlinx.serialization.json"

private const val NULL = "JsonNull"

private const val DECODE = "Pass the tree along, or decode it into a @Serializable class with decodeFromJsonElement and read that."

private const val ENCODE = "Write a @Serializable class and encode it, with encodeToJsonElement where a tree is needed."

private const val NODE = "a node of a JSON tree, read or built by hand."

private const val ABSENT = "Leave null to the @Serializable class the tree is decoded into or encoded from."

private const val TYPED = "Decode the text into a @Serializable class, which may keep a part it does not read as a JsonElement."

private val EMPTY = setOf("emptyMap()", "emptyList()")

private val NODES = setOf("JsonObject", "JsonArray", "JsonPrimitive")

private val TYPES = NODES + setOf("JsonElement", NULL)

private val BUILDERS = setOf("buildJsonObject", "buildJsonArray")

private val SHORT = setOf("put", "add", "addAll")

private val FILLERS = SHORT + setOf("putJsonObject", "putJsonArray", "addJsonObject", "addJsonArray")

private val NUMBERS = listOf("int", "long", "double", "float", "boolean").flatMap { listOf(it, it + "OrNull") }

private val NESTS = BUILDERS + FILLERS - SHORT

private val READERS = setOf("jsonObject", "jsonArray", "jsonPrimitive", "jsonNull", "contentOrNull") + NUMBERS

private val LIBRARY = TYPES + BUILDERS + FILLERS + READERS

private val MEMBERS =
    setOf(
        "get",
        "getValue",
        "getOrDefault",
        "getOrElse",
        "containsKey",
        "keys",
        "values",
        "entries",
        "content",
        "isString",
        "forEach",
        "map",
        "mapNotNull",
        "flatMap",
        "filter",
        "first",
        "firstOrNull",
        "single",
        "singleOrNull"
    )
