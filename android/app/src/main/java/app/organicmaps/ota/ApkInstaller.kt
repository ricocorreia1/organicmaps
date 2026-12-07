package app.organicmaps.ota

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * Installs an APK with PackageInstaller.Session, as app stores do. The session gets the bytes of
 * the APK; the only thing the user sees is the system confirmation, which arrives at
 * [ApkInstallReceiver] as STATUS_PENDING_USER_ACTION.
 */
object ApkInstaller {
    /** @throws IllegalArgumentException with the reason when the APK can't update this app. */
    fun install(context: Context, apkFile: File): Int {
        require(apkFile.exists() && apkFile.length() > 0) { "The APK is missing or empty" }
        checkSameSigner(context, apkFile)

        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkFile.length())
        }
        val sessionId = packageInstaller.createSession(params)
        packageInstaller.openSession(sessionId).use { session ->
            apkFile.inputStream().use { input ->
                session.openWrite("base.apk", 0, apkFile.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }
            session.commit(buildStatusSender(context, sessionId))
        }
        return sessionId
    }

    /**
     * Rejects an APK of another package or signed with another key before the session is opened.
     * Android would refuse the update anyway, but here it fails with a clear reason and without the
     * install prompt. If the signature of the file can't be read, the decision is left to Android.
     */
    private fun checkSameSigner(context: Context, apkFile: File) {
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, signingFlags())
        requireNotNull(archive) { "The APK is invalid or corrupted" }
        require(archive.packageName == context.packageName) { "The APK is of another app (${archive.packageName})" }
        val apkSigners = signerDigests(archive) ?: return
        val installedSigners = signerDigests(pm.getPackageInfo(context.packageName, signingFlags())) ?: return
        require(apkSigners.isNotEmpty() && apkSigners == installedSigners) { "The APK is signed with another key" }
    }

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

    /** SHA-256 of the signing certificates, or null if they can't be read. */
    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String>? {
        val certificates: Array<Signature>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signingInfo = info.signingInfo ?: return null
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
            } else {
                info.signatures
            }
        if (certificates.isNullOrEmpty())
            return null
        val digest = MessageDigest.getInstance("SHA-256")
        return certificates.map { digest.digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) } }
            .toSet()
    }

    private fun buildStatusSender(context: Context, sessionId: Int): IntentSender {
        val intent = Intent(context, ApkInstallReceiver::class.java).setAction(ApkInstallReceiver.ACTION)
        // The system fills the status extras in, so the intent has to be mutable.
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, sessionId, intent, mutable or PendingIntent.FLAG_UPDATE_CURRENT)
            .intentSender
    }
}
