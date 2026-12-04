package com.kruxsys.klex.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.IntentCompat
import java.io.File

/**
 * Hands a verified APK to Android's installer through a PackageInstaller session (no FileProvider needed).
 * The outcome arrives at [UpdateInstallReceiver]; the user always confirms.
 */
internal object UpdateInstaller {

    /** Writes [file] into a new session and commits it. Blocking: call off the main thread. */
    fun install(context: Context, file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("klex.apk", 0, file.length()).use { out ->
                        input.copyTo(out, 64 * 1024)
                        session.fsync(out)
                    }
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java)
                    .setAction(UpdateInstallReceiver.ACTION)
                    .setPackage(context.packageName)
                // ✅ Mutable: the installer adds EXTRA_STATUS / EXTRA_INTENT to it. The intent is explicit.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(context, id, intent, flags)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }
}

/** What the installer reported, for the activity (or kept until one is listening). */
sealed class UpdateEvent {
    data class ConfirmNeeded(val confirm: Intent) : UpdateEvent()
    object Installed : UpdateEvent()
    object Aborted : UpdateEvent()
    data class Failed(val message: String?) : UpdateEvent()
}

/** The bridge from [UpdateInstallReceiver] to the activity's [UpdateController]. Main thread only. */
internal object UpdateEvents {
    var listener: ((UpdateEvent) -> Unit)? = null
        set(value) {
            field = value
            val held = pending
            if (value != null && held != null) {
                pending = null
                value(held)
            }
        }
    private var pending: UpdateEvent? = null

    /** Delivered now, or held for the next listener. Returns whether someone took it. */
    fun post(event: UpdateEvent): Boolean {
        val l = listener
        if (l != null) {
            l(event)
            return true
        }
        pending = event
        return false
    }
}

/** Receives the PackageInstaller session's status. */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(UpdateHttp.TAG, "install status $status ${message.orEmpty()}")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                // The activity launches it when it is in front; otherwise try from here.
                if (UpdateEvents.listener != null) {
                    UpdateEvents.post(UpdateEvent.ConfirmNeeded(confirm))
                } else {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Log.w(UpdateHttp.TAG, "couldn't open the installer: ${e.javaClass.simpleName}")
                        UpdateEvents.post(UpdateEvent.ConfirmNeeded(confirm))
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> UpdateEvents.post(UpdateEvent.Installed)
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateEvents.post(UpdateEvent.Aborted)
            else -> UpdateEvents.post(UpdateEvent.Failed(message))
        }
    }

    companion object {
        const val ACTION = "com.kruxsys.klex.update.INSTALL_STATUS"
    }
}
