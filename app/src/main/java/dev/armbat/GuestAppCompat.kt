package dev.armbat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.zip.ZipFile

/**
 * Whether the archive is built on Jetpack Compose.
 *
 * Such an application loads hardware bitmaps, so its dialogs have to be drawn
 * by the GPU. The guest display's scaling compatibility info rules that out
 * (ViewRootImpl never accelerates a window that has a translator).
 */
internal fun usesCompose(apkPath: String): Boolean = runCatching {
    ZipFile(apkPath).use { apk ->
        listOf(
            "lib/armeabi-v7a/libandroidx.graphics.path.so",
            "META-INF/androidx.compose.ui_ui.version",
        ).any { apk.getEntry(it) != null }
    }
}.getOrDefault(false)

/**
 * Points a system settings screen about the archive at the container.
 *
 * The archive is not installed, so "allow this application to install" and its
 * siblings can only be answered for the package that really runs the code.
 */
internal fun redirectOwnSettings(intent: Intent, guestPackage: String?, hostPackage: String): Intent {
    val data = intent.data
    if (intent.action?.startsWith("android.settings.") != true ||
        data?.scheme != "package" || data.schemeSpecificPart != guestPackage
    ) {
        return intent
    }
    return Intent(intent).setData(Uri.fromParts("package", hostPackage, null))
}

/**
 * The domain verification manager asks the system about a package by name, and
 * the system has no record of the archive's: the question goes out under the
 * container's name instead.
 */
internal fun guestDomainVerification(context: Context, guestPackage: String): Any? = runCatching {
    val real = context.getSystemService(Context.DOMAIN_VERIFICATION_SERVICE) ?: return null
    val field = real.javaClass.getDeclaredField("mDomainVerificationManager")
    field.isAccessible = true
    val service = field.get(real)
    val api = field.type
    val renaming = InvocationHandler { _, method, args ->
        val renamed: Array<Any?> = (args ?: emptyArray())
            .map { if (it == guestPackage) context.packageName else it }
            .toTypedArray()
        try {
            method.invoke(service, *renamed).also { listPlayDomains(it) }
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }
    val proxy = Proxy.newProxyInstance(api.classLoader, arrayOf(api), renaming)
    val constructor = real.javaClass.getDeclaredConstructor(Context::class.java, api)
    constructor.isAccessible = true
    constructor.newInstance(context, proxy)
}.onFailure { ArmbatLog.w("Armbat", "guest domain verification: $it") }.getOrNull()

/**
 * The container declares no web domains, so the state comes back with an empty
 * map, where an installed application would find its own domains listed. Aurora
 * takes the first entry for each of these without looking.
 */
private fun listPlayDomains(result: Any?) {
    val state = result as? DomainVerificationUserState ?: return
    runCatching {
        listOf("play.google.com", "market.android.com").forEach {
            state.hostToStateMap.putIfAbsent(it, DomainVerificationUserState.DOMAIN_STATE_NONE)
        }
    }.onFailure { ArmbatLog.w("Armbat", "guest domain list: $it") }
}

/**
 * A guest's receiver as the platform sees it.
 *
 * The platform delivers a broadcast with the container's context, and a library
 * that looks for its own Application there (Hilt does) throws. The wrapper
 * hands over the guest context the receiver was registered on.
 */
internal class GuestReceiver private constructor(
    private val receiver: BroadcastReceiver,
    private val context: Context,
) : BroadcastReceiver() {
    override fun onReceive(ignored: Context, intent: Intent) {
        // goAsync() and the ordered-broadcast calls live in the pending result,
        // so it travels with the call.
        pending(receiver, pendingResult(this))
        try {
            receiver.onReceive(context, intent)
        } finally {
            pending(this, pendingResult(receiver))
            pending(receiver, null)
        }
    }

    companion object {
        private val wrappers = IdentityHashMap<BroadcastReceiver, GuestReceiver>()

        private val getter by lazy {
            BroadcastReceiver::class.java.getDeclaredMethod("getPendingResult")
                .apply { isAccessible = true }
        }

        private val setter by lazy {
            BroadcastReceiver::class.java
                .getDeclaredMethod("setPendingResult", BroadcastReceiver.PendingResult::class.java)
                .apply { isAccessible = true }
        }

        private fun pendingResult(of: BroadcastReceiver): Any? = getter.invoke(of)

        private fun pending(of: BroadcastReceiver, result: Any?) {
            setter.invoke(of, result)
        }

        @Synchronized
        fun wrap(receiver: BroadcastReceiver, context: Context): BroadcastReceiver =
            wrappers.getOrPut(receiver) { GuestReceiver(receiver, context) }

        @Synchronized
        fun release(receiver: BroadcastReceiver): BroadcastReceiver =
            wrappers.remove(receiver) ?: receiver
    }
}
