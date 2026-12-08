package com.parallelc.micts

import android.os.Build
import android.os.Process
import android.content.pm.ApplicationInfo
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** Experimental Android 17 compatibility; only called from the Google package hook. */
internal object BuildSpoof27 {
    private var nativeLoaded = false
    private val allowedFields = setOf("MANUFACTURER", "BRAND", "MODEL", "DEVICE")
    @JvmStatic private external fun makeWritable(field: Field, modifiers: Int): Boolean

    // Modern module classloaders need not expose the module's native search path.
    // Fall back to the module APK, selecting ABIs for the current Google process.
    @Synchronized
    private fun loadNative(info: ApplicationInfo) {
        if (nativeLoaded) return
        var failure = runCatching { System.loadLibrary("micts_art27") }.exceptionOrNull()
        if (failure == null) {
            nativeLoaded = true
            return
        }
        val candidates = mutableListOf<String>()
        info.nativeLibraryDir?.let { candidates += File(it, "libmicts_art27.so").absolutePath }
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        for (apk in listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()) {
            for (abi in abis) candidates += "$apk!/lib/$abi/libmicts_art27.so"
        }
        for (path in candidates.distinct()) {
            val error = runCatching { System.load(path) }.exceptionOrNull()
            if (error == null) {
                nativeLoaded = true
                return
            }
            failure = error
        }
        throw UnsatisfiedLinkError("Cannot load MiCTS Android 17 compatibility library").apply {
            initCause(failure)
        }
    }

    fun write(field: Field, value: String, moduleInfo: ApplicationInfo) {
        require(field.declaringClass == Build::class.java && field.type == String::class.java)
        require(field.name in allowedFields)
        require(Modifier.isStatic(field.modifiers))
        field.isAccessible = true
        try {
            field.set(null, value)
        } catch (original: IllegalAccessException) {
            if (Build.VERSION.SDK_INT != 37) throw original
            // Prefer a framework implementation if exposed to this module classloader.
            val frameworkSucceeded = runCatching {
                val helper = Class.forName("de.robv.android.xposed.XposedHelpers")
                helper.getMethod("setStaticObjectField", Class::class.java, String::class.java, Any::class.java)
                    .invoke(null, field.declaringClass, field.name, value)
                field.get(null) == value
            }.getOrDefault(false)
            if (!frameworkSucceeded) {
                val fresh = field.declaringClass.getDeclaredField(field.name)
                fresh.isAccessible = true
                loadNative(moduleInfo)
                if (!makeWritable(fresh, fresh.modifiers)) throw original
                // Obtain a fresh reflection object after the ART metadata change.
                val writable = field.declaringClass.getDeclaredField(field.name)
                writable.isAccessible = true
                writable.set(null, value)
            }
        }
        check(field.declaringClass.getDeclaredField(field.name).apply { isAccessible = true }.get(null) == value) {
            "Read-back mismatch: ${field.name}"
        }
    }
}
