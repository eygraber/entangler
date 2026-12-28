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

package com.android.tools.lint.detector.api

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.lang.invoke.MethodHandles
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Has lint's [Project] answer for its unit-test, instrumented-test and test-fixture source folders with the list a client put
 * on it under [UNIT_TEST_FOLDERS], [INSTRUMENTATION_TEST_FOLDERS] or [TEST_FIXTURES_FOLDERS], and with its own answer when
 * none was put. Lint's own answer is empty for every project but one built from a Gradle lint model, and a project read from
 * a descriptor cannot be told the folders or be subclassed.
 *
 * The class is defined from lint's own with those three getters wrapped, so it has to be defined before anything in the class
 * loader uses [Project]. It lives in the package of [Project] because a class is defined from inside its package.
 */
object AnsweredFolders {
    private val installed = AtomicBoolean()

    /** Defines [Project], once for a class loader. A version it cannot be defined for is reported and keeps lint's own answers. */
    fun install() {
        if (!installed.compareAndSet(false, true)) {
            return
        }
        try {
            val stock = checkNotNull(javaClass.classLoader.getResourceAsStream("$PROJECT.class")) { "no $PROJECT.class" }
            MethodHandles.lookup().defineClass(checkNotNull(answering(stock.use { it.readBytes() })) { "$PROJECT has other getters" })
        } catch (failure: LinkageError) {
            report(failure)
        } catch (failure: Exception) {
            report(failure)
        }
    }

    /**
     * The class in [stock] with each getter of [KEYS] renamed and, under its name, a method that returns the list among the
     * client properties under the getter's key, else what the renamed getter returns. Null when a getter is not there.
     */
    internal fun answering(stock: ByteArray): ByteArray? {
        val reader = ClassReader(stock)
        val writer = ClassWriter(reader, 0)
        var wrapped = 0
        val wrapping =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<String>?,
                ): MethodVisitor? {
                    val key = KEYS[name]
                    if (key == null || descriptor != GETTER || access and Opcodes.ACC_STATIC != 0) {
                        return super.visitMethod(access, name, descriptor, signature, exceptions)
                    }
                    wrapped++
                    answer(super.visitMethod(access, name, descriptor, signature, exceptions), reader.className, name, key)
                    return super.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_SYNTHETIC, name + STOCK, descriptor, signature, exceptions)
                }
            }
        reader.accept(wrapping, 0)
        return writer.toByteArray().takeIf { wrapped == KEYS.size }
    }

    private fun answer(method: MethodVisitor, owner: String, name: String, key: String) {
        val stock = Label()
        method.visitCode()
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitLdcInsn(key)
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "getClientProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", false)
        method.visitVarInsn(Opcodes.ASTORE, 1)
        method.visitVarInsn(Opcodes.ALOAD, 1)
        method.visitTypeInsn(Opcodes.INSTANCEOF, LIST)
        method.visitJumpInsn(Opcodes.IFEQ, stock)
        method.visitVarInsn(Opcodes.ALOAD, 1)
        method.visitTypeInsn(Opcodes.CHECKCAST, LIST)
        method.visitInsn(Opcodes.ARETURN)
        method.visitLabel(stock)
        method.visitFrame(Opcodes.F_APPEND, 1, arrayOf("java/lang/Object"), 0, null)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, name + STOCK, GETTER, false)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(2, 2)
        method.visitEnd()
    }

    private fun report(failure: Throwable) {
        System.err.println("entangler: lint's projects name no test or test-fixture source folders: $failure")
    }
}

/** The client property a [Project] answers `getUnitTestSourceFolders` with, a list of files. */
const val UNIT_TEST_FOLDERS = "entangler.unitTestSourceFolders"

/** The client property a [Project] answers `getInstrumentationTestSourceFolders` with, a list of files. */
const val INSTRUMENTATION_TEST_FOLDERS = "entangler.instrumentationTestSourceFolders"

/** The client property a [Project] answers `getTestFixturesSourceFolders` with, a list of files. */
const val TEST_FIXTURES_FOLDERS = "entangler.testFixturesSourceFolders"

private const val PROJECT = "com/android/tools/lint/detector/api/Project"
private const val LIST = "java/util/List"
private const val GETTER = "()Ljava/util/List;"
private const val STOCK = "\$stock"
private val KEYS =
    mapOf(
        "getUnitTestSourceFolders" to UNIT_TEST_FOLDERS,
        "getInstrumentationTestSourceFolders" to INSTRUMENTATION_TEST_FOLDERS,
        "getTestFixturesSourceFolders" to TEST_FIXTURES_FOLDERS,
    )
