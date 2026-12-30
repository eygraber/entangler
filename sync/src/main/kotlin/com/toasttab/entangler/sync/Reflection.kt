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

package com.toasttab.entangler.sync

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Reads property [name] through its getter. Build plugins use class loaders this code cannot access, so task and extension
 * properties are read by name. A Kotlin `internal` property's getter name includes the module name after a dollar sign.
 */
@Suppress("UNCHECKED_CAST")
fun <T> Any.read(name: String): T {
    val getter = "get${name.replaceFirstChar(Char::uppercaseChar)}"
    val method =
        javaClass.methods.firstOrNull {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && (it.name == getter || it.name.startsWith("$getter$"))
        } ?: throw NoSuchMethodException("${javaClass.name} has no $getter")
    return call(method, this) as T
}

/** [read], or null when this object has no such property. */
fun <T> Any.readOrNull(name: String): T? =
    try {
        read(name)
    } catch (_: NoSuchMethodException) {
        null
    }

/** The value of field [name] declared by this object's class or a superclass, or null when no such field exists. */
fun Any.field(name: String): Any? {
    var type: Class<*>? = javaClass
    while (type != null) {
        val found = type.declaredFields.firstOrNull { it.name == name }
        if (found != null) {
            found.isAccessible = true
            return found.get(this)
        }
        type = type.superclass
    }
    return null
}

/** Whether [type] or a superclass is, or implements, the class or interface named [name]. */
fun implements(type: Class<*>?, name: String): Boolean =
    type != null && (type.name == name || implements(type.superclass, name) || type.interfaces.any { implements(it, name) })

/** Invokes [method] on [owner], or null for a static method. Rethrows exceptions from the method without wrapping them. */
fun call(method: Method, owner: Any?, vararg arguments: Any?): Any? {
    method.isAccessible = true
    try {
        return method.invoke(owner, *arguments)
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    }
}
