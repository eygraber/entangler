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
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Reports each use of kotlinx.serialization's JSON tree: an import or a qualified name of one of its types or builders, and a
 * call of `parseToJsonElement`. The files that have to read or write JSON whose shape they do not own are named by the rule's
 * `excludes` in the configuration.
 */
class NoRawJson(
    config: Config
) : Rule(config, "JSON is read and written as @Serializable classes, not as a tree of JsonElement.") {
    override fun visitImportDirective(importDirective: KtImportDirective) {
        val name = importDirective.importedFqName?.asString()
        if (name in TREE) {
            found(importDirective, "$name is kotlinx.serialization's JSON tree.")
        }
    }

    override fun visitUserType(type: KtUserType) {
        super.visitUserType(type)
        val name = type.text.substringBefore('<')
        if (name in TREE) {
            found(type, "$name is kotlinx.serialization's JSON tree.")
        }
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        val selector = expression.selectorExpression
        val called = (selector as? KtCallExpression)?.calleeExpression ?: selector
        val name = expression.receiverExpression.text + "." + called?.text
        if (name in TREE) {
            found(expression, "$name is kotlinx.serialization's JSON tree.")
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.calleeExpression?.text == PARSE) {
            found(expression, "$PARSE reads JSON as a tree.")
        }
    }

    private fun found(element: KtElement, message: String) {
        report(Finding(Entity.from(element), "$message Decode a @Serializable class instead."))
    }
}

private const val PARSE = "parseToJsonElement"

private val TREE =
    listOf("JsonObject", "JsonElement", "JsonArray", "JsonPrimitive", "buildJsonObject", "buildJsonArray")
        .map { "kotlinx.serialization.json.$it" }
        .toSet()
