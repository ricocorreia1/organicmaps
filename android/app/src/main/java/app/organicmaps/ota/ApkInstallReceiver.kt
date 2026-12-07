package app.organicmaps.ota

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import androidx.core.content.IntentCompat
import app.organicmaps.R
import app.organicmaps.sdk.util.log.Logger

/**
 * Gets the status of the install session of [ApkInstaller]: launches the confirmation the system
 * asks for and reports a failure. On success the system restarts the app in the new version.
 */
class ApkInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirmation != null) {
                    context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    Logger.w(TAG, "No confirmation intent from the system")
                }
            }

            PackageInstaller.STATUS_SUCCESS -> Logger.i(TAG, "The update is installed")

            // The user dismissed the confirmation: nothing to report.
            PackageInstaller.STATUS_FAILURE_ABORTED -> Logger.i(TAG, "The update is cancelled")

            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status=$status"
                Logger.w(TAG, "The update failed: $message")
                Toast.makeText(context, context.getString(R.string.ota_install_failed, message), Toast.LENGTH_LONG)
                    .show()
            }
        }
    }

    companion object {
        const val ACTION = "app.organicmaps.ota.APK_INSTALL_STATUS"
        private val TAG = ApkInstallReceiver::class.java.simpleName
    }
}
