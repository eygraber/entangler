package com.toasttab.entangler.bridge.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

private val PROTOCOL = DetektProtocol::class.java.packageName
private val PROTOCOLS = listOf(DetektProtocol::class.java, LintProtocol::class.java, SpotlessProtocol::class.java)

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
        ).flatMap(::classes) + type.declaredClasses + type.permittedSubclasses.orEmpty()

/** Every class a call through one of the protocols can name, the protocol's own classes followed into what they name in turn. */
private fun reachable(): Set<Class<*>> {
    val reached = linkedSetOf<Class<*>>()
    val ahead = ArrayDeque(PROTOCOLS)
    while (ahead.isNotEmpty()) {
        val type = ahead.removeFirst()
        if (reached.add(type) && type.packageName == PROTOCOL) {
            ahead += named(type)
        }
    }
    return reached
}

class ProtocolTest {
    @Test
    fun `a signature names only types that the worker and a bridge share, which are the JDK's and the protocol's own`() {
        val foreign = reachable().filterNot { it.isPrimitive || it.name.startsWith("java.") || it.packageName == PROTOCOL }

        assertThat(foreign).isEmpty()
    }

    @Test
    fun `the types looked at include those named only inside a list, nested in another, or as one of the replies a call may give`() {
        val inside = listOf(DetektSource::class.java, CompileError::class.java, SpotlessRequest.Step::class.java, SpotlessUnreadable::class.java)

        assertThat(reachable()).containsAtLeastElementsIn(inside)
    }
}
