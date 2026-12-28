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

package com.toasttab.entangler.analyzer.api.tool

import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

/** The package of the contract between the two halves of an analyzer. */
val CONTRACT: String = ToolHalf::class.java.packageName

/** The classes [type] names: its own, and those of its type arguments, bounds and array elements. */
private fun classes(type: Type): List<Class<*>> =
    when (type) {
        is Class<*> -> listOf(generateSequence(type) { it.componentType }.last())
        is ParameterizedType -> classes(type.rawType) + type.actualTypeArguments.flatMap(::classes)
        is GenericArrayType -> classes(type.genericComponentType)
        is WildcardType -> (type.upperBounds + type.lowerBounds).flatMap(::classes)
        is TypeVariable<*> -> type.bounds.flatMap(::classes)
        else -> emptyList()
    }

/**
 * The classes the signatures of [type] name, and those that are part of it: the ones nested in it and the ones a sealed type
 * permits. What only the compiler calls is left out.
 */
private fun named(type: Class<*>): List<Class<*>> =
    (
        type.declaredConstructors.filterNot { it.isSynthetic }.flatMap { it.genericParameterTypes.toList() } +
            type.declaredMethods.filterNot { it.isSynthetic }.flatMap { it.genericParameterTypes.toList() + it.genericReturnType } +
            type.declaredFields.map { it.genericType } +
            type.genericInterfaces + listOfNotNull(type.genericSuperclass)
        )
        .flatMap(::classes) + type.declaredClasses + type.permittedSubclasses.orEmpty()

/**
 * Every class a call between the two halves of an analyzer can name: [roots] followed into what they name in turn, as far as
 * that is in one of the [shared] packages, which both halves load from the worker.
 */
fun reachable(roots: List<Class<*>>, shared: Set<String>): Set<Class<*>> {
    val reached = linkedSetOf<Class<*>>()
    val ahead = ArrayDeque(roots)
    while (ahead.isNotEmpty()) {
        val type = ahead.removeFirst()
        if (reached.add(type) && type.packageName in shared) {
            ahead += named(type)
        }
    }
    return reached
}

/** The classes among [reached] that the two halves do not share: neither the JDK's nor of one of the [shared] packages. */
fun foreign(reached: Set<Class<*>>, shared: Set<String>): List<Class<*>> =
    reached.filterNot { it.isPrimitive || it.name.startsWith("java.") || it.packageName in shared }
