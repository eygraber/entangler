package com.toasttab.entangler.analyzer.shared

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Makes a compiler environment built after a classpath jar was rewritten read the jar as it is now.
 *
 * The jar file system lists a jar's entries once and hands that list to every environment in the class loader, so an environment
 * built after a rebuild would resolve the classes the rebuild changed and miss the ones it added.
 */
internal object RebuiltJars {
    private val checking = ReentrantLock()
    private val opened = mutableMapOf<String, Long>()
    private var reported = false

    /**
     * Call before building an environment over [classpath]. Calls take turns, so no environment is built between a rebuild being
     * noticed and the jar's old list of entries being dropped.
     */
    fun forget(classpath: Collection<String>) {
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
                try {
                    if (ApplicationManager.getApplication() != null) {
                        (
                            VirtualFileManager.getInstance().getFileSystem(
                                StandardFileSystems.JAR_PROTOCOL
                            ) as CoreJarFileSystem
                            ).clearHandlersCache()
                    }
                } catch (failure: Throwable) {
                    if (!reported) {
                        reported = true
                        System.err.println("entangler: a rebuilt jar keeps its old list of classes: $failure")
                    }
                }
            }
        }
    }
}
