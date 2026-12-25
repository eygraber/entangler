package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private open class Base {
    private val hidden = "from the base"
}

private class Held : Base() {
    private val own = "from the class"
    internal val mangled = "internal"
    val plain = "public"

    fun getFailing(): String =
        error("cannot be read")

    companion object {
        @JvmStatic
        fun getShared(): String =
            "static"
    }
}

class ReflectionTest {
    private val held = Held()

    @Test
    fun `a property is read through its getter, whether or not the getter carries a module's name`() {
        assertThat(held.read<String>("plain")).isEqualTo("public")
        assertThat(held.read<String>("mangled")).isEqualTo("internal")
    }

    @Test
    fun `an object without the property says which getter it lacks`() {
        val failure = assertThrows<NoSuchMethodException> { held.read<String>("absent") }

        assertThat(failure).hasMessageThat().contains("getAbsent")
        assertThat(held.readOrNull<String>("absent")).isNull()
        assertThat(held.readOrNull<String>("plain")).isEqualTo("public")
    }

    @Test
    fun `a static method is not a property of the object`() {
        assertThat(held.readOrNull<String>("shared")).isNull()
    }

    @Test
    fun `a getter that fails throws its own failure`() {
        val failure = assertThrows<IllegalStateException> { held.read<String>("failing") }

        assertThat(failure).hasMessageThat().isEqualTo("cannot be read")
    }

    @Test
    fun `a field is read from the class that declares it`() {
        assertThat(held.field("own")).isEqualTo("from the class")
        assertThat(held.field("hidden")).isEqualTo("from the base")
        assertThat(held.field("absent")).isNull()
    }
}
