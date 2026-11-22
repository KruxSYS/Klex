package com.example.plexsync

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Switching Plex Home user, shared by the "Who's watching?" list at start (AuthActivity) and the
 * picker in the menu and Settings (PlexLibraryActivity): the PIN prompt and the switch itself.
 */
object HomeUserSwitch {

    /** Owner's token for Home calls: kept aside after the first switch, else the one in use. */
    fun accountToken(prefs: AppPrefs): String = prefs.accountToken ?: prefs.activeToken

    /** Whether [user] is the one in use (the owner when no Home user was picked). */
    fun isCurrent(prefs: AppPrefs, user: HomeUser): Boolean =
        prefs.homeUserId?.let { it == user.id } ?: user.admin

    /** A number pad for [user]'s PIN; [onPin] gets what was typed (nothing on cancel). */
    fun askPin(context: Context, user: HomeUser, onPin: (String) -> Unit) {
        val input = EditText(context).apply {
            hint = "PIN"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(4))
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val frame = FrameLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(context)
            .setTitle("PIN for ${user.title}")
            .setView(frame)
            .setPositiveButton("OK") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onPin) }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    /** Switch to [user] and save the new token; null on success, else a message to show. */
    suspend fun switch(context: Context, prefs: AppPrefs, user: HomeUser, pin: String?): String? {
        val accountToken = accountToken(prefs)
        val token = try {
            withContext(Dispatchers.IO) { PlexHome.switchTo(accountToken, PlexClientId.get(context), user, pin) }
        } catch (c: CancellationException) {
            throw c
        } catch (_: PlexHome.WrongPinException) {
            return "Wrong PIN for ${user.title}"
        } catch (t: Throwable) {
            return "Couldn't switch user: ${t.message ?: "error"}"
        }
        // The owner's token is kept aside the first time, so switching back always works.
        if (prefs.accountToken == null) prefs.accountToken = accountToken
        prefs.activeToken = token
        prefs.homeUserId = if (user.admin) null else user.id
        prefs.homeUserTitle = user.title
        return null
    }

    /** The household, or an empty list when it can't be read. Blocking; call on IO. */
    fun users(context: Context, prefs: AppPrefs): List<HomeUser> = usersOrNull(context, prefs).orEmpty()

    /**
     * The Home users, or null when plex.tv can't be reached at all (no network, DNS, timeout) so the
     * caller can offer Retry. Any other failure (e.g. an account without Plex Home) is no users.
     */
    fun usersOrNull(context: Context, prefs: AppPrefs): List<HomeUser>? = try {
        PlexHome.users(accountToken(prefs), PlexClientId.get(context))
    } catch (_: java.io.IOException) {
        null
    } catch (_: Exception) {
        emptyList()
    }
}
