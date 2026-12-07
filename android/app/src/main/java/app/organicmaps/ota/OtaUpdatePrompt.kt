package app.organicmaps.ota

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.organicmaps.R
import app.organicmaps.sdk.util.log.Logger
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Checks for an update when the map is opened and walks the user through it: the offer, the
 * download with its progress and the hand-over to the system installer.
 */
class OtaUpdatePrompt(private val activity: FragmentActivity) : DefaultLifecycleObserver {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var downloadCancelled: AtomicBoolean? = null
    private var checking = false

    init {
        activity.lifecycle.addObserver(this)
    }

    /**
     * Offers the published version if it is newer than the installed one.
     * @param manual the user asked for it: the manifest is fetched now, a postponed version is offered
     * again and the outcome is always reported.
     */
    @JvmOverloads
    fun check(manual: Boolean = false) {
        if (checking || dialog != null)
            return
        checking = true
        val context = activity.applicationContext
        if (manual)
            Toast.makeText(context, R.string.ota_checking, Toast.LENGTH_SHORT).show()
        executor.execute {
            val info = OtaUpdate.checkForUpdate(context, force = manual)
            val failed = OtaUpdate.lastCheckFailed
            mainHandler.post {
                checking = false
                if (!isResumed() || dialog != null)
                    return@post
                if (info != null && (manual || info.versionCode != postponedVersionCode)) {
                    showOffer(info)
                } else if (manual) {
                    val message = if (failed) R.string.ota_check_failed else R.string.ota_up_to_date
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun isResumed() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun showOffer(info: OtaUpdate.UpdateInfo) {
        val message = buildString {
            append(activity.getString(R.string.ota_update_version, info.versionName))
            if (info.notes.isNotBlank())
                append("\n\n").append(info.notes)
        }
        dialog = MaterialAlertDialogBuilder(activity, R.style.MwmTheme_AlertDialog)
            .setTitle(R.string.ota_update_available)
            .setMessage(message)
            // Asked again when the app is started next time.
            .setNegativeButton(R.string.ota_later) { _, _ -> postponedVersionCode = info.versionCode }
            .setPositiveButton(R.string.ota_update) { _, _ -> mainHandler.post { startDownload(info) } }
            .setOnDismissListener { dialog = null }
            .show()
    }

    private fun startDownload(info: OtaUpdate.UpdateInfo) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_ota_progress, null)
        val progress = view.findViewById<LinearProgressIndicator>(R.id.ota_progress)
        val status = view.findViewById<TextView>(R.id.ota_status)
        val cancelled = AtomicBoolean(false)
        downloadCancelled = cancelled

        val progressDialog = MaterialAlertDialogBuilder(activity, R.style.MwmTheme_AlertDialog)
            .setTitle(R.string.ota_downloading)
            .setView(view)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }
            .setOnDismissListener { dialog = null }
            .show()
        dialog = progressDialog

        val context = activity.applicationContext
        var shownPercent = -1
        executor.execute {
            val file = OtaUpdate.download(
                context,
                info,
                onProgress = { received, total ->
                    val percent = if (total > 0) (received * 100 / total).toInt() else -1
                    if (percent != shownPercent) {
                        shownPercent = percent
                        mainHandler.post {
                            progress.isIndeterminate = percent < 0
                            if (percent >= 0)
                                progress.setProgressCompat(percent, true)
                            status.text = activity.getString(
                                R.string.ota_progress,
                                received / BYTES_IN_MB,
                                if (total > 0) total / BYTES_IN_MB else 0,
                            )
                        }
                    }
                },
                isCancelled = { cancelled.get() },
            )
            mainHandler.post {
                if (dialog === progressDialog)
                    progressDialog.dismiss()
                if (cancelled.get())
                    return@post
                if (file == null) {
                    Toast.makeText(context, R.string.ota_download_failed, Toast.LENGTH_LONG).show()
                    return@post
                }
                try {
                    ApkInstaller.install(context, file)
                } catch (e: Exception) {
                    Logger.w(TAG, "Can't install the update: $e")
                    Toast.makeText(
                        context,
                        context.getString(R.string.ota_install_failed, e.message.orEmpty()),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        // A dialog must not outlive its activity; a download in progress is dropped with it.
        downloadCancelled?.set(true)
        dialog?.dismiss()
        dialog = null
    }

    companion object {
        private val TAG = OtaUpdatePrompt::class.java.simpleName
        private const val BYTES_IN_MB = 1024L * 1024

        private val executor = Executors.newSingleThreadExecutor()

        // The version the user answered "Later" to: not offered again until the app is restarted.
        private var postponedVersionCode = -1L
    }
}
