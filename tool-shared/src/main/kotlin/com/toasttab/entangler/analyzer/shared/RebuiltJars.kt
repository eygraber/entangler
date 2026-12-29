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

package com.toasttab.entangler.analyzer.shared

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * Makes a compiler environment built after a classpath jar was rewritten read the jar as it is now.
 *
 * The jar file system lists a jar's entries once and hands that list to every environment in the class loader, so an environment
 * built after a rebuild would resolve the classes the rebuild changed and miss the ones it added.
 */
internal object RebuiltJars {
    private val checking = ReentrantLock()
    private val building = ReentrantReadWriteLock()
    private val opened = mutableMapOf<String, Long>()
    private var reported = false

    /**
     * What [build] makes: an environment over [classpath], which reads each jar as it is when the build begins. A jar's old list
     * of entries is dropped for every environment at once, and one being built across that would look classes up in two lists
     * and find none, so the drop waits for every build under way, and no build begins during it. Not to be called from [build].
     */
    fun <T> fresh(classpath: Collection<String>, build: () -> T): T {
        checking.withLock {
            var rebuilt = false
            for (entry in classpath) {
                if (!entry.endsWith(".jar")) {
                    continue
                }
                val modified = File(entry).lastModified()
                val before = opened.put(entry, modified)
                rebuilt = rebuilt || (before != null && before != modified)
            }
            if (rebuilt) {
                building.writeLock().withLock(::drop)
            }
        }
        return building.readLock().withLock(build)
    }

    private fun drop() {
        try {
            if (ApplicationManager.getApplication() != null) {
                (VirtualFileManager.getInstance().getFileSystem(StandardFileSystems.JAR_PROTOCOL) as CoreJarFileSystem).clearHandlersCache()
            }
        } catch (failure: Throwable) {
            if (!reported) {
                reported = true
                System.err.println("entangler: a rebuilt jar keeps its old list of classes: $failure")
            }
        }
    }
}
