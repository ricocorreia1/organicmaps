package app.organicmaps.ota

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.WorkerThread
import androidx.core.content.pm.PackageInfoCompat
import app.organicmaps.sdk.util.log.Logger
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Over-the-air updates of this fork: a small JSON manifest in a GitHub repository points to the APK
 * of the latest version, which is downloaded, verified and handed to the system installer.
 *
 * The manifest:
 * ```
 * { "applicationId": "app.organicmaps.profileable", "versionCode": 26120703, "versionName": "2026.12.07-3",
 *   "notes": "...", "apks": { "arm64-v8a": { "url": "https://github.com/...", "sha256": "<hex>" } } }
 * ```
 * The hash is mandatory, and [ApkInstaller] also requires the APK to be signed with the key of the
 * installed app, so a tampered manifest ends in an error instead of an install prompt.
 */
object OtaUpdate {
    private val TAG = OtaUpdate::class.java.simpleName

    private const val MANIFEST_URL =
        "https://raw.githubusercontent.com/ricocorreia1/organicmaps-releases/main/manifest.json"

    // The download link of a GitHub release redirects to its file servers.
    private val ALLOWED_APK_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "raw.githubusercontent.com",
    )

    // The APK is about 100 MB; nothing legitimate is beyond this.
    private const val MAX_APK_BYTES = 400L * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 64 * 1024
    private const val TIMEOUT_MS = 20_000
    private const val FETCH_THROTTLE_MS = 15 * 60 * 1000L
    private const val USER_AGENT = "OrganicMapsFork/OTA"
    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

    data class UpdateInfo(
        val versionCode: Long,
        val versionName: String,
        val url: String,
        val sha256: String,
        val notes: String,
    )

    /** Whether the last fetch of the manifest failed, as opposed to finding no newer version. */
    @Volatile
    var lastCheckFailed = false
        private set

    private var lastFetchAt = -FETCH_THROTTLE_MS
    private var cached: UpdateInfo? = null

    /**
     * Returns the published version if it is newer than the installed one. The manifest is fetched
     * at most once in 15 minutes unless [force] is set.
     */
    @WorkerThread
    @Synchronized
    fun checkForUpdate(context: Context, force: Boolean = false): UpdateInfo? {
        val now = SystemClock.elapsedRealtime()
        if (force || now - lastFetchAt >= FETCH_THROTTLE_MS) {
            lastFetchAt = now
            cached = try {
                parseManifest(context, fetchManifest()).also { lastCheckFailed = false }
            } catch (e: Exception) {
                Logger.w(TAG, "Can't check for an update: $e")
                lastCheckFailed = true
                null
            }
        }
        return cached?.takeIf { it.versionCode > installedVersionCode(context) }
    }

    private fun installedVersionCode(context: Context): Long =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    private fun fetchManifest(): String {
        // raw.githubusercontent.com caches for minutes; the parameter gets a just published manifest.
        val connection = open(URL("$MANIFEST_URL?_=${System.currentTimeMillis()}"))
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK)
                throw IOException("HTTP ${connection.responseCode}")
            val bytes = connection.inputStream.use { it.readNBytesCompat(MAX_MANIFEST_BYTES + 1) }
            if (bytes.size > MAX_MANIFEST_BYTES)
                throw IOException("The manifest is too big")
            return String(bytes, Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    /** Returns null for a manifest of another build variant or without an APK for this device. */
    private fun parseManifest(context: Context, text: String): UpdateInfo? {
        val json = JSONObject(text)
        if (json.optString("applicationId") != context.packageName)
            return null
        val apks = json.optJSONObject("apks") ?: return null
        val apk = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { apks.optJSONObject(it) } ?: return null
        val info = UpdateInfo(
            versionCode = json.optLong("versionCode"),
            versionName = json.optString("versionName"),
            url = apk.optString("url"),
            sha256 = apk.optString("sha256").lowercase(),
            notes = json.optString("notes"),
        )
        if (!isAllowedApkUrl(info.url) || !SHA256_HEX.matches(info.sha256)) {
            Logger.w(TAG, "The manifest is ignored: bad APK url or hash")
            return null
        }
        return info
    }

    private fun isAllowedApkUrl(url: String): Boolean = try {
        val parsed = URL(url)
        parsed.protocol == "https" && parsed.host.lowercase() in ALLOWED_APK_HOSTS
    } catch (e: Exception) {
        false
    }

    private fun open(url: URL): HttpURLConnection {
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Cache-Control", "no-cache")
        return connection
    }

    /**
     * Downloads the APK into the cache and verifies its hash.
     * @param onProgress receives the downloaded and the total bytes; the total is -1 when unknown.
     * @param isCancelled is polled between the chunks.
     * @return the verified file, or null on any failure or cancellation.
     */
    @WorkerThread
    fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (received: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): File? {
        val file = File(context.cacheDir, "ota-update.apk")
        try {
            val connection = open(URL(info.url))
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK)
                    throw IOException("HTTP ${connection.responseCode}")
                // The redirects were followed: the file must still come from GitHub.
                if (!isAllowedApkUrl(connection.url.toString()))
                    throw IOException("Redirected to ${connection.url.host}")
                val total = connection.contentLengthLong
                if (total > MAX_APK_BYTES)
                    throw IOException("The APK is too big")

                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                connection.inputStream.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (isCancelled())
                                throw IOException("Cancelled")
                            val read = input.read(buffer)
                            if (read < 0)
                                break
                            received += read
                            if (received > MAX_APK_BYTES)
                                throw IOException("The APK is too big")
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            onProgress(received, total)
                        }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (hash != info.sha256)
                    throw IOException("The hash of the APK does not match the manifest")
                return file
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Logger.w(TAG, "Can't download the update: $e")
            file.delete()
            return null
        }
    }

    // InputStream.readNBytes() needs API 33.
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val result = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (result.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - result.size()))
            if (read < 0)
                break
            result.write(buffer, 0, read)
        }
        return result.toByteArray()
    }
}
