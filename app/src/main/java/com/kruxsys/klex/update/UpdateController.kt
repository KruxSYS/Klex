package com.kruxsys.klex.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.BuildConfig
import com.kruxsys.klex.R
import com.kruxsys.klex.ui.common.ErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The updater as the activity sees it: the automatic check (once a day, only while browsing), the manual
 * check from Settings, the offer, the download with its progress, the checks, the unknown-sources step and
 * the install. Created in the activity's onCreate (it registers an activity result).
 */
class UpdateController(
    private val activity: AppCompatActivity,
    private val prefs: AppPrefs,
    private val host: Host
) {
    interface Host {
        /** Nothing playing, no watch party: an offer may appear. */
        val canOfferNow: Boolean
        fun showMessage(text: String)
    }

    private val feedUrl = BuildConfig.UPDATE_FEED_URL
    private val allowCleartext = BuildConfig.UPDATE_FEED_OVERRIDDEN

    /** False in a build without a feed (KRUXSYS_UPDATE_URL=none) or with one the rules refuse. */
    val enabled: Boolean = UpdateUrls.feedAllowed(feedUrl, allowCleartext)

    private val updatesDir: File get() = File(activity.cacheDir, "updates")

    private var checkJob: Job? = null
    private var autoCheckJob: Job? = null
    private var downloadJob: Job? = null

    /** An update found while watching, offered once the user is back to browsing. */
    private var heldOffer: UpdateInfo? = null

    /** Downloaded and verified, waiting for the unknown-sources permission. */
    private var readyApk: File? = null

    private var dialog: AlertDialog? = null

    /** What Settings shows under "Check for updates" (null = the default text). */
    var lastStatus: String? = null
        private set

    private val permissionLauncher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val apk = readyApk ?: return@registerForActivityResult
        if (canInstall()) install(apk) else showInfo(R.string.update_refused_title, activity.getString(R.string.update_permission_still_off))
    }

    // ------------------- lifecycle -------------------

    fun onStart() {
        UpdateEvents.listener = ::onInstallEvent
        announceInstalled()
        if (!enabled) return
        autoCheckJob?.cancel()
        autoCheckJob = activity.lifecycleScope.launch {
            // Let Home load first; the check is never urgent.
            delay(AUTO_CHECK_DELAY_MS)
            maybeAutoCheck()
        }
    }

    fun onStop() {
        autoCheckJob?.cancel()
        if (UpdateEvents.listener != null) UpdateEvents.listener = null
    }

    fun onDestroy() {
        dialog?.dismiss()
        dialog = null
    }

    /** The player closed or the room ended: offer what was held, or run a due check. */
    fun onBrowsing() {
        if (!host.canOfferNow) return
        val held = heldOffer
        if (held != null) {
            heldOffer = null
            if (dialog?.isShowing != true) showOffer(held)
            return
        }
        maybeAutoCheck()
    }

    // ------------------- checking -------------------

    private fun maybeAutoCheck() {
        if (!enabled || checkJob?.isActive == true || downloadJob?.isActive == true || !host.canOfferNow) return
        if (!UpdatePolicy.shouldAutoCheck(prefs.autoUpdateCheck, System.currentTimeMillis(), prefs.lastUpdateCheckMs, lastAttemptMs)) return
        check(manual = false, onStatus = null)
    }

    /** Settings › Check for updates: always checks now; [onStatus] gets the line to show. */
    fun checkNow(onStatus: (String) -> Unit) {
        if (!enabled) return
        checkJob?.cancel()
        lastStatus = activity.getString(R.string.update_checking)
        onStatus(lastStatus!!)
        check(manual = true, onStatus = onStatus)
    }

    private fun check(manual: Boolean, onStatus: ((String) -> Unit)?) {
        lastAttemptMs = System.currentTimeMillis()
        checkJob = activity.lifecycleScope.launch {
            val info = try {
                UpdateHttp.fetchFeed(feedUrl, allowCleartext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // ✅ The automatic check stays silent on errors; only the log hears about it.
                Log.w(UpdateHttp.TAG, "update check failed (${if (manual) "manual" else "automatic"}): ${e.javaClass.simpleName}: ${e.message}")
                if (manual) report(onStatus, activity.getString(R.string.update_check_failed, describe(e)), toast = true)
                return@launch
            }
            prefs.lastUpdateCheckMs = System.currentTimeMillis()
            val installedCode = UpdateVerifier.installedVersionCode(activity)
            val availability = UpdateFeed.availability(info, installedCode, Build.VERSION.SDK_INT)
            Log.i(UpdateHttp.TAG, "feed ${info.version} (${info.versionCode}), installed $installedCode: $availability")
            when (availability) {
                UpdateAvailability.AVAILABLE -> {
                    val code = info.versionCode ?: return@launch
                    if (!UpdatePolicy.shouldOffer(code, prefs.skippedUpdateCode, manual)) return@launch
                    if (manual) report(onStatus, activity.getString(R.string.update_available_status, info.version), toast = false)
                    if (manual || host.canOfferNow) showOffer(info) else heldOffer = info
                }
                UpdateAvailability.UP_TO_DATE -> if (manual) {
                    report(onStatus, activity.getString(R.string.update_up_to_date, UpdateVerifier.installedVersionName(activity)), toast = true)
                }
                UpdateAvailability.NEEDS_NEWER_ANDROID -> if (manual) {
                    report(onStatus, activity.getString(R.string.update_needs_android, info.version), toast = true)
                }
                UpdateAvailability.INCOMPLETE -> if (manual) {
                    report(onStatus, activity.getString(R.string.update_incomplete, info.version), toast = true)
                }
            }
        }
    }

    private fun report(onStatus: ((String) -> Unit)?, text: String, toast: Boolean) {
        lastStatus = text
        onStatus?.invoke(text)
        if (toast) host.showMessage(text)
    }

    private fun describe(e: Throwable): String = when (e) {
        is UpdateHttpException -> activity.getString(R.string.update_http_error, e.code)
        is UpdateFeedException -> activity.getString(R.string.update_feed_unreadable)
        is UpdateTooLargeException -> activity.getString(R.string.update_too_large)
        else -> ErrorText.describe(e)
    }

    // ------------------- offer -------------------

    private fun showOffer(info: UpdateInfo) {
        if (activity.isFinishing || activity.isDestroyed) return
        val code = info.versionCode ?: return
        val message = buildString {
            info.sizeBytes?.let { append(activity.getString(R.string.update_offer_size, Formatter.formatShortFileSize(activity, it))).append('\n') }
            append(activity.getString(R.string.update_offer_installed, UpdateVerifier.installedVersionName(activity)))
            info.notes?.let { append("\n\n").append(activity.getString(R.string.update_offer_notes)).append('\n').append(it) }
        }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available_title, info.version))
            .setMessage(message)
            .setPositiveButton(R.string.update_action_update) { _, _ -> startDownload(info) }
            .setNegativeButton(R.string.update_action_later, null)
            .setNeutralButton(R.string.update_action_skip) { _, _ ->
                prefs.skippedUpdateCode = code
                host.showMessage(activity.getString(R.string.update_skipped, info.version))
            }
            .create()
            .also { it.focusOnShow(AlertDialog.BUTTON_POSITIVE) }
        dialog?.show()
    }

    // ------------------- download + checks -------------------

    private fun startDownload(info: UpdateInfo) {
        if (downloadJob?.isActive == true) return
        readyApk = null
        val view = activity.layoutInflater.inflate(R.layout.dialog_update_progress, null)
        val bar = view.findViewById<ProgressBar>(R.id.updateProgressBar)
        val text = view.findViewById<TextView>(R.id.updateProgressText)
        text.text = activity.getString(R.string.update_progress_unknown, Formatter.formatShortFileSize(activity, 0))
        val progress = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_downloading_title, info.version))
            .setView(view)
            .setNegativeButton(R.string.update_action_cancel) { _, _ -> cancelDownload() }
            .setOnCancelListener { cancelDownload() }
            .create()
            .also { it.focusOnShow(AlertDialog.BUTTON_NEGATIVE) }
        dialog?.dismiss()
        dialog = progress
        progress.show()

        downloadJob = activity.lifecycleScope.launch {
            val file = try {
                UpdateHttp.download(info, updatesDir) { done, total ->
                    activity.runOnUiThread { showProgress(bar, text, done, total) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.dismiss()
                showInfo(R.string.update_refused_title, activity.getString(R.string.update_download_failed, describe(e)))
                return@launch
            }
            text.text = activity.getString(R.string.update_verifying)
            progress.getButton(AlertDialog.BUTTON_NEGATIVE)?.visibility = View.INVISIBLE
            val problem = withContext(Dispatchers.IO) {
                runCatching { UpdateVerifier.verify(activity, file, info) }
                    .getOrElse { Log.w(UpdateHttp.TAG, "verify failed: ${it.javaClass.simpleName}"); file.delete(); ApkProblem.NOT_AN_APK }
            }
            progress.dismiss()
            if (problem != null) {
                Log.w(UpdateHttp.TAG, "refused ${info.version}: $problem")
                showInfo(R.string.update_refused_title, activity.getString(problemText(problem)))
                return@launch
            }
            readyApk = file
            if (canInstall()) install(file) else askForPermission()
        }
    }

    private fun cancelDownload() {
        if (downloadJob?.isActive != true) return
        downloadJob?.cancel()
        host.showMessage(activity.getString(R.string.update_cancelled))
    }

    private fun showProgress(bar: ProgressBar, text: TextView, done: Long, total: Long?) {
        val doneText = Formatter.formatShortFileSize(activity, done)
        if (total != null && total > 0) {
            val permille = (done * 1000 / total).coerceIn(0, 1000).toInt()
            bar.progress = permille
            text.text = activity.getString(R.string.update_progress, permille / 10, doneText, Formatter.formatShortFileSize(activity, total))
        } else {
            text.text = activity.getString(R.string.update_progress_unknown, doneText)
        }
    }

    private fun problemText(p: ApkProblem): Int = when (p) {
        ApkProblem.SIZE -> R.string.update_problem_size
        ApkProblem.HASH -> R.string.update_problem_hash
        ApkProblem.NOT_AN_APK -> R.string.update_problem_not_apk
        ApkProblem.WRONG_PACKAGE -> R.string.update_problem_package
        ApkProblem.NOT_NEWER -> R.string.update_problem_not_newer
        ApkProblem.SIGNATURE -> R.string.update_problem_signature
    }

    // ------------------- unknown sources + install -------------------

    private fun canInstall(): Boolean = activity.packageManager.canRequestPackageInstalls()

    private fun askForPermission() {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.update_permission_title)
            .setMessage(R.string.update_permission_message)
            .setPositiveButton(R.string.update_permission_open) { _, _ -> openUnknownSources() }
            .setNegativeButton(R.string.update_action_later, null)
            .create()
            .also { it.focusOnShow(AlertDialog.BUTTON_POSITIVE) }
        dialog?.show()
    }

    private fun openUnknownSources() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${activity.packageName}".toUri())
        try {
            permissionLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            // ✅ Some TV builds have no such screen: say where the switch is instead.
            Log.w(UpdateHttp.TAG, "no unknown-sources screen on this device")
            showInfo(R.string.update_permission_title, activity.getString(R.string.update_permission_manual))
        }
    }

    private fun install(file: File) {
        if (!file.isFile) return
        host.showMessage(activity.getString(R.string.update_installing))
        val fromCode = UpdateVerifier.installedVersionCode(activity)
        activity.lifecycleScope.launch {
            prefs.updateFromCode = fromCode
            val error = withContext(Dispatchers.IO) { runCatching { UpdateInstaller.install(activity, file) }.exceptionOrNull() }
            if (error != null) {
                prefs.updateFromCode = 0
                Log.w(UpdateHttp.TAG, "install session failed: ${error.javaClass.simpleName}: ${error.message}")
                showInfo(R.string.update_refused_title, activity.getString(R.string.update_install_failed, describe(error)))
            }
        }
    }

    private fun onInstallEvent(event: UpdateEvent) {
        when (event) {
            is UpdateEvent.ConfirmNeeded -> try {
                activity.startActivity(event.confirm)
            } catch (e: Exception) {
                prefs.updateFromCode = 0
                showInfo(R.string.update_refused_title, activity.getString(R.string.update_install_failed, e.javaClass.simpleName))
            }
            UpdateEvent.Installed -> announceInstalled()
            UpdateEvent.Aborted -> {
                prefs.updateFromCode = 0
                host.showMessage(activity.getString(R.string.update_cancelled))
            }
            is UpdateEvent.Failed -> {
                prefs.updateFromCode = 0
                showInfo(
                    R.string.update_refused_title,
                    activity.getString(R.string.update_install_failed, event.message ?: activity.getString(R.string.update_install_failed_unknown))
                )
            }
        }
    }

    /** After an update the app restarts: say so once, and drop the downloaded file. */
    private fun announceInstalled() {
        val from = prefs.updateFromCode
        if (from <= 0) return
        val now = UpdateVerifier.installedVersionCode(activity)
        if (now <= from) return
        prefs.updateFromCode = 0
        readyApk = null
        host.showMessage(activity.getString(R.string.update_installed, UpdateVerifier.installedVersionName(activity)))
        val dir = updatesDir
        activity.lifecycleScope.launch(Dispatchers.IO) { dir.deleteRecursively() }
    }

    private fun showInfo(title: Int, message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        dialog?.dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.update_ok, null)
            .create()
            .also { it.focusOnShow(AlertDialog.BUTTON_POSITIVE) }
        dialog?.show()
    }

    /** ✅ Focus starts on the main button, for a D-pad (a touch screen ignores it). */
    private fun AlertDialog.focusOnShow(which: Int) {
        setOnShowListener { getButton(which)?.requestFocus() }
    }

    companion object {
        private const val AUTO_CHECK_DELAY_MS = 8_000L

        /** The last automatic try in this process (failures wait an hour; see [UpdatePolicy]). */
        private var lastAttemptMs = 0L
    }
}
