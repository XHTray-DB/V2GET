package com.v2ray.ang.v2get

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the new app version (the link the admin put in the Worker) into the app's cache and hands it to the
 * system installer, so the person never leaves the app to fetch it. Only an APK of this very app is accepted.
 */
object V2GetApkInstaller {
    /** The link did not lead to an APK of this app (a web page, another app): the caller falls back to the browser. */
    class NotApk(message: String) : Exception(message)

    fun looksLikeApk(url: String): Boolean =
        url.substringBefore('#').substringBefore('?').endsWith(".apk", ignoreCase = true)

    private fun dir(context: Context): File = File(context.cacheDir, "update").apply { mkdirs() }

    fun file(context: Context): File = File(dir(context), "v2get-update.apk")

    /** Blocking. [onProgress] gets the bytes done and the total (-1 when the server does not say). */
    @Throws(Exception::class)
    fun download(context: Context, url: String, onProgress: (Long, Long) -> Unit): File {
        if (!url.startsWith("https://", ignoreCase = true)) throw NotApk("not https")
        val out = file(context)
        val part = File(dir(context), "v2get-update.part")
        part.delete()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "V2GET-Updater")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            if (conn.contentType.orEmpty().lowercase().startsWith("text/html")) throw NotApk("a web page")
            val total = conn.contentLengthLong
            var done = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
            if (total > 0 && part.length() != total) throw IOException("incomplete download")
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            conn?.disconnect()
        }
        // Only an APK of this app goes on to the installer: anything else is thrown away here.
        val info = context.packageManager.getPackageArchiveInfo(part.absolutePath, 0)
        if (info == null || info.packageName != context.packageName) {
            part.delete()
            throw NotApk("not an APK of this app")
        }
        out.delete()
        if (!part.renameTo(out)) throw IOException("cannot keep the file")
        return out
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Opens the page where the person allows this app to install apps. */
    fun openInstallPermission(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Opens the system's install dialog for [apk]. */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.cache", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
