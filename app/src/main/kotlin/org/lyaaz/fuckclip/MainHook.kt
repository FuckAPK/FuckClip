package org.lyaaz.fuckclip

import android.app.AppOpsManager
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException

class MainHook : XposedModule() {

    @Volatile
    private var settings: Settings? = null

    @Volatile
    private var isSystemServer: Boolean = false

    @Volatile
    private var systemServerClassLoader: ClassLoader? = null

    private val supportsHotReload: Boolean
        get() = apiVersion >= XposedInterface.API_102

    private fun initSettings() {
        settings = runCatching {
            val prefs = getRemotePreferences("${BuildConfig.APPLICATION_ID}_preferences")
            Settings.getInstance(prefs)
        }.onFailure {
            log(Log.WARN, TAG, "Remote preferences unavailable", it)
        }.getOrNull()
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        isSystemServer = param.isSystemServer
        initSettings()
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!isSystemServer) return
        systemServerClassLoader = param.classLoader
        hookSystemServer(param.classLoader, registry = null)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        if (!supportsHotReload) return false
        val state = HashMap<String, Any?>(1)
        state[KEY_SYSTEM_SERVER_CLASS_LOADER] = systemServerClassLoader
        param.setSavedInstanceState(state)
        log(Log.INFO, TAG, "FC: preparing hot reload (isSystemServer=$isSystemServer)")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        isSystemServer = param.isSystemServer
        if (!supportsHotReload) return
        initSettings()
        val state = param.savedInstanceState as? Map<*, *>
        systemServerClassLoader = state?.get(KEY_SYSTEM_SERVER_CLASS_LOADER) as? ClassLoader

        val registry = HotReloadRegistry(param.oldHookHandles)
        val classLoader = systemServerClassLoader
        if (isSystemServer && classLoader != null) {
            hookSystemServer(classLoader, registry)
        }
        registry.unhookRemaining(this)
    }

    private fun hookSystemServer(classLoader: ClassLoader, registry: HotReloadRegistry?) {

        val clipboardServiceClass = runCatching {
            Class.forName(
                "com.android.server.clipboard.ClipboardService",
                false,
                classLoader
            )
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to find ClipboardService", it)
        }.getOrNull() ?: return

        runCatching {
            // Android 14–17 include attribution/device IDs.
            // Hook the terminal overload, not its forwarding overload.
            // AOSP: frameworks/base/services/core/java/com/android/server/clipboard/ClipboardService.java
            val method = clipboardServiceClass.declaredMethods.singleOrNull {
                it.name == "clipboardAccessAllowed" &&
                    it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.contentEquals(arrayOf(
                        Int::class.java, String::class.java, String::class.java,
                        Int::class.java, Int::class.java, Int::class.java, Boolean::class.java
                    ))
            } ?: run {
                log(Log.WARN, TAG, "Skipping unknown clipboardAccessAllowed signature")
                return
            }
            installHook(
                id = HOOK_ID_CLIPBOARD_ACCESS,
                executable = method,
                registry = registry,
                hooker = ClipboardAccessAllowedHooker(clipboardServiceClass)
            )
            for (candidate in clipboardServiceClass.declaredMethods) {
                if (candidate != method && candidate.name == "clipboardAccessAllowed") {
                    runCatching { deoptimize(candidate) }
                }
            }
        }.onFailure {
            val level = if (it is ReflectiveOperationException) Log.WARN else Log.ERROR
            log(level, TAG, "Could not hook clipboardAccessAllowed", it)
        }.onSuccess {
            log(Log.INFO, TAG, "FC: hooked clipboardAccessAllowed")
            hookNotification(clipboardServiceClass, classLoader, registry)
        }
    }

    private fun hookNotification(
        clipboardServiceClass: Class<*>,
        classLoader: ClassLoader,
        registry: HotReloadRegistry?
    ) {
        runCatching {
            val method = clipboardServiceClass.declaredMethods.singleOrNull {
                if (it.name != "showAccessNotificationLocked") return@singleOrNull false
                val types = it.parameterTypes
                if (types.size !in 4..5 ||
                    types[0] != String::class.java ||
                    types[1] != Int::class.java ||
                    types[2] != Int::class.java
                ) return@singleOrNull false
                val clipboardName = types[3].name
                when {
                    // Android 14–15.
                    types.size == 4 &&
                        clipboardName == "${clipboardServiceClass.name}\$Clipboard" ->
                        it.returnType == Void.TYPE
                    // Android 16 returns void; Android 17 returns whether a toast was shown.
                    types.size == 5 &&
                        clipboardName == "${clipboardServiceClass.name}\$Clipboard" &&
                        types[4] == Int::class.java ->
                        it.returnType == Void.TYPE || it.returnType == Boolean::class.javaPrimitiveType
                    else -> false
                }
            } ?: run {
                log(Log.WARN, TAG, "Skipping unknown showAccessNotificationLocked signature")
                return
            }
            val suppressedResult = if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            installHook(
                id = HOOK_ID_CLIPBOARD_NOTIFICATION,
                executable = method,
                registry = registry,
                hooker = ClipboardNotificationHooker(suppressedResult)
            )
            // showAccessNotificationLocked is a private single-caller method invoked from
            // ClipboardImpl.getPrimaryClip; deoptimize ClipboardImpl read entrypoints so ART
            // AOT inlining cannot bypass either hook.
            runCatching {
                val implClass = Class.forName(
                    "${clipboardServiceClass.name}\$ClipboardImpl",
                    false,
                    classLoader
                )
                for (candidate in implClass.declaredMethods) {
                    if (candidate.name in CLIPBOARD_IMPL_CALLERS) {
                        runCatching { deoptimize(candidate) }
                    }
                }
            }
            log(Log.INFO, TAG, "FC: hooked showAccessNotificationLocked")
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook showAccessNotificationLocked", it)
        }
    }

    private fun installHook(
        id: String,
        executable: Executable,
        registry: HotReloadRegistry?,
        hooker: Hooker
    ): HookHandle {
        if (supportsHotReload && registry != null) {
            val oldHandle = registry.find(id, executable)
            if (oldHandle != null) {
                val replaced = oldHandle.replaceHook(hooker)
                registry.consume(id)
                return replaced
            }
        }
        val builder = hook(executable)
        if (supportsHotReload) {
            builder.setId(id)
        }
        return builder.intercept(hooker)
    }

    private class HotReloadRegistry(oldHandles: List<HookHandle>) {
        private val remainingById = LinkedHashMap<String, HookHandle>()
        private val remainingUnkeyed = ArrayList<HookHandle>()

        init {
            for (handle in oldHandles) {
                val id = runCatching { handle.id }.getOrNull()
                if (!id.isNullOrEmpty() && !remainingById.containsKey(id)) {
                    remainingById[id] = handle
                } else {
                    remainingUnkeyed.add(handle)
                }
            }
        }

        fun find(id: String, executable: Executable): HookHandle? {
            val existing = remainingById[id] ?: return null
            return if (existing.executable == executable) existing else null
        }

        fun consume(id: String) {
            remainingById.remove(id)
        }

        fun unhookRemaining(module: XposedModule) {
            val stale = ArrayList<HookHandle>(remainingById.size + remainingUnkeyed.size)
            stale.addAll(remainingById.values)
            stale.addAll(remainingUnkeyed)
            remainingById.clear()
            remainingUnkeyed.clear()
            for (handle in stale) {
                runCatching {
                    handle.unhook()
                }.onFailure {
                    module.log(Log.WARN, TAG, "Failed to unhook stale handle ${handle.executable}", it)
                }
            }
        }
    }

    private inner class ClipboardAccessAllowedHooker(serviceClass: Class<*>) : Hooker {
        // Resolve metadata once. If a ROM changes these security checks, do not install the bypass.
        private val appOpsField = serviceClass.getDeclaredField("mAppOps").apply { isAccessible = true }
        private val appOpsClass = appOpsField.type
        private val checkOp = appOpsClass.getMethod("checkOp", Int::class.java, Int::class.java, String::class.java)
        private val noteOp = appOpsClass.getMethod(
            "noteOp", Int::class.java, Int::class.java, String::class.java,
            String::class.java, String::class.java
        )

        init {
            if (checkOp.returnType != Int::class.java ||
                noteOp.returnType != Int::class.java
            ) throw NoSuchMethodException("Unknown clipboard security-check signature")
        }

        override fun intercept(chain: Chain): Any? {
            val packageName = chain.getArg(1) as? String ?: return chain.proceed()
            // Writes, unselected packages, and unknown operations retain the entire original path.
            if (chain.getArg(0) != OP_READ_CLIPBOARD || settings?.isEnabled(packageName) != true) {
                return chain.proceed()
            }
            val service = chain.thisObject
            val uid = chain.getArg(3) as Int
            val appOps = appOpsField.get(service) as AppOpsManager
            try {
                // Match AOSP ordering: authenticate first, even if the device is invalid.
                appOps.checkPackage(uid, packageName)
                if (chain.getArg(5) == DEVICE_ID_INVALID) {
                    return false
                }
                // Only the focus/background gate is bypassed. Preserve both AppOps mode and
                // shouldNoteOp: metadata probes must not become clipboard-read audit events.
                val shouldNoteOp = chain.getArg(6) as Boolean
                val mode = if (!shouldNoteOp) {
                    checkOp.invoke(appOps, OP_READ_CLIPBOARD, uid, packageName)
                } else {
                    noteOp.invoke(appOps, OP_READ_CLIPBOARD, uid, packageName, chain.getArg(2), null)
                }
                return mode == MODE_ALLOWED
            } catch (error: InvocationTargetException) {
                // Reflection must not turn SecurityException (or any AppOps failure) into access.
                throw error.targetException
            }
        }
    }

    private inner class ClipboardNotificationHooker(private val suppressedResult: Any?) : Hooker {
        override fun intercept(chain: Chain): Any? {
            val packageName = chain.getArg(0) as? String ?: return chain.proceed()
            if (settings?.isEnabled(packageName) == true) {
                return suppressedResult
            }
            return chain.proceed()
        }
    }

    companion object {
        private const val TAG = "FuckClip"
        private const val KEY_SYSTEM_SERVER_CLASS_LOADER = "systemServerClassLoader"
        private const val HOOK_ID_CLIPBOARD_ACCESS = "clipboard_access_allowed"
        private const val HOOK_ID_CLIPBOARD_NOTIFICATION = "show_access_notification_locked"
        // Hidden AppOpsManager constant: proto_logging/stats/enums/app/enums.proto.
        private const val OP_READ_CLIPBOARD = 29
        private const val MODE_ALLOWED = 0
        // Context.DEVICE_ID_INVALID in Android 14–17.
        private const val DEVICE_ID_INVALID = -1
        private val CLIPBOARD_IMPL_CALLERS = setOf(
            "getPrimaryClip",
            "getPrimaryClipDescription",
            "hasPrimaryClip",
            "hasClipboardText",
            "getPrimaryClipSource"
        )
    }
}
