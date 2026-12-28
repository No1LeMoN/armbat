package dev.armbat

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.widget.Toast
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Installations a guest asks for, offered to the container's own library.
 *
 * The session is the system's, so the guest writes its APKs as usual. At commit
 * the container takes a copy and asks where it should go: into the library, or
 * on to the system's installer.
 */
object GuestInstalls {
    private const val TAG = "Armbat"
    private val main = Handler(Looper.getMainLooper())

    /** The activity hosting the guest; dialogs are drawn over it. */
    @Volatile
    var host: WeakReference<Activity>? = null

    /**
     * Makes an installer see a 32-bit phone. Stores choose what to download
     * from these fields, and the library runs 32-bit code.
     */
    fun present32BitDevice() {
        val abis32 = arrayOf("armeabi-v7a", "armeabi")
        val values = listOf(
            "SUPPORTED_ABIS" to abis32.clone(),
            "SUPPORTED_32_BIT_ABIS" to abis32.clone(),
            "SUPPORTED_64_BIT_ABIS" to emptyArray<String>(),
            "CPU_ABI" to abis32[0],
            "CPU_ABI2" to abis32[1],
        )
        for ((name, value) in values) {
            runCatching {
                val field = Build::class.java.getDeclaredField(name)
                field.isAccessible = true
                field.set(null, value)
            }.onFailure { ArmbatLog.w(TAG, "guest abi $name: $it") }
        }
    }

    /** The IPackageInstallerSession [real], with commit answered by the container. */
    fun session(real: Any, sessionId: Int): Any {
        val api = Class.forName("android.content.pm.IPackageInstallerSession")
        val handler = InvocationHandler { _, method, args ->
            val forward = {
                try {
                    method.invoke(real, *(args ?: emptyArray()))
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            }
            val status = args?.firstOrNull() as? IntentSender
            if (method.name != "commit" || status == null || !offer(api, real, sessionId, status, forward)) {
                forward()
            } else {
                null
            }
        }
        return Proxy.newProxyInstance(api.classLoader, arrayOf(api), handler)
    }

    /** Asks the user about a committed session, or false to leave it to the system. */
    private fun offer(
        api: Class<*>,
        real: Any,
        sessionId: Int,
        status: IntentSender,
        system: () -> Any?,
    ): Boolean {
        val activity = host?.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: return false
        val context = activity.applicationContext
        val directory = File(context.cacheDir, "guest-install/$sessionId")
        val parts = runCatching { copy(api, real, directory) }
            .onFailure { ArmbatLog.w(TAG, "guest install copy", it) }
            .getOrNull()
        if (parts.isNullOrEmpty()) {
            directory.deleteRecursively()
            return false
        }
        val abis = parts.flatMapTo(HashSet()) { abis(it) }
        val forArmbat = abis.isEmpty() || abis.any { it.startsWith("armeabi") }
        val forPhone = abis.isEmpty() || "arm64-v8a" in abis

        fun report(code: Int, message: String? = null) {
            runCatching {
                val result = Intent()
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    .putExtra(PackageInstaller.EXTRA_STATUS, code)
                    .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, message)
                status.sendIntent(context, 0, result, null, null)
            }.onFailure { ArmbatLog.w(TAG, "guest install status", it) }
            // The staged session was only a way to receive the files.
            runCatching { api.getMethod("abandon").invoke(real) }
                .onFailure { ArmbatLog.w(TAG, "guest install session: $it") }
            directory.deleteRecursively()
        }

        main.post {
            val dialog = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.guest_install_title)
                .setMessage(
                    if (forArmbat) R.string.guest_install_question else R.string.guest_install_64_bit,
                )
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    report(PackageInstaller.STATUS_FAILURE_ABORTED)
                }
                .setOnCancelListener { report(PackageInstaller.STATUS_FAILURE_ABORTED) }
            if (forArmbat) {
                dialog.setPositiveButton(R.string.guest_install_library) { _, _ ->
                    install(context, directory, parts) { added ->
                        if (added) {
                            report(PackageInstaller.STATUS_SUCCESS)
                        } else {
                            report(PackageInstaller.STATUS_FAILURE, "armbat could not read the APK")
                        }
                    }
                }
            }
            if (forPhone) {
                dialog.setNeutralButton(R.string.guest_install_phone) { _, _ ->
                    directory.deleteRecursively()
                    runCatching { system() }
                        .onFailure { ArmbatLog.w(TAG, "guest install commit", it) }
                }
            }
            runCatching { dialog.show() }.onFailure {
                ArmbatLog.w(TAG, "guest install dialog", it)
                report(PackageInstaller.STATUS_FAILURE, "no window to ask in")
            }
        }
        return true
    }

    private fun copy(api: Class<*>, real: Any, directory: File): List<File> {
        directory.deleteRecursively()
        check(directory.mkdirs()) { "cannot create $directory" }
        @Suppress("UNCHECKED_CAST")
        val names = api.getMethod("getNames").invoke(real) as Array<String>
        val openRead = api.getMethod("openRead", String::class.java)
        return names.mapIndexed { index, name ->
            val part = File(directory, "part-$index.apk")
            val source = openRead.invoke(real, name) as ParcelFileDescriptor
            ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                part.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
            }
            part
        }
    }

    private fun abis(apk: File): List<String> = runCatching {
        ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.startsWith("lib/") && it.name.endsWith(".so") }
                .map { it.name.split('/')[1] }
                .distinct()
                .toList()
        }
    }.getOrDefault(emptyList())

    private fun install(
        context: Context,
        directory: File,
        parts: List<File>,
        done: (Boolean) -> Unit,
    ) {
        Toast.makeText(context, R.string.guest_install_working, Toast.LENGTH_LONG).show()
        Thread({
            val result = runCatching {
                val archive = parts.singleOrNull() ?: File(directory, "bundle.apks").also { bundle ->
                    ZipOutputStream(bundle.outputStream().buffered(1 shl 16)).use { out ->
                        out.setLevel(Deflater.NO_COMPRESSION)
                        for (part in parts) {
                            out.putNextEntry(ZipEntry(part.name))
                            part.inputStream().use { it.copyTo(out, 1 shl 16) }
                            out.closeEntry()
                        }
                    }
                }
                Library(context).import(Uri.fromFile(archive))
            }.onFailure { ArmbatLog.w(TAG, "guest install", it) }.getOrNull()
            val added = result is Library.Import.Added || result is Library.Import.Duplicate
            main.post {
                val text = if (added) R.string.guest_install_done else R.string.error_read_apk
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                done(added)
            }
        }, "armbat-guest-install").start()
    }
}
