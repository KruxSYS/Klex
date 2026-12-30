package com.kruxsys.klex.update

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter

/** One button of a [buttonDialog]; [action] runs after the dialog is dismissed (null = just close). */
class DialogButton(val label: CharSequence, val primary: Boolean = false, val action: (() -> Unit)? = null)

/**
 * An AlertDialog whose buttons are Klex buttons (2.7.1). ✅ The built-in button bar (setPositiveButton …)
 * left the update prompt unusable with a remote: its borderless buttons have no [clickOnDpadCenter] (a
 * plain click listener isn't enough on every TV, see TvViews) and no visible focus on our dark dialog,
 * so nothing seemed selectable. Here every button is `Widget.Plex.Button(.Primary)` (cyan on focus),
 * clicks on OK and on tap, chains LEFT/RIGHT, and the first [primary] one (else the first) takes focus.
 * The message stays AlertDialog's own scrolling panel; [content] (e.g. a progress bar) goes above the row.
 */
fun Activity.buttonDialog(
    title: CharSequence,
    message: CharSequence?,
    buttons: List<DialogButton>,
    content: View? = null,
    onCancel: (() -> Unit)? = null
): ButtonDialog {
    val root = LayoutInflater.from(this).inflate(R.layout.dialog_buttons, null) as LinearLayout
    val row = root.findViewById<LinearLayout>(R.id.dialogButtonRow)
    if (content != null) root.addView(content, 0)
    val builder = AlertDialog.Builder(this).setTitle(title).setView(root)
    if (message != null) builder.setMessage(message)
    if (onCancel != null) builder.setOnCancelListener { onCancel() }
    val dialog = builder.create()
    val views = buttons.mapIndexed { i, b ->
        val v = LayoutInflater.from(this).inflate(
            if (b.primary) R.layout.dialog_button_primary else R.layout.dialog_button, row, false
        ) as TextView
        v.id = View.generateViewId()
        v.text = b.label
        if (i > 0) (v.layoutParams as LinearLayout.LayoutParams).marginStart = resources.getDimensionPixelSize(R.dimen.dialog_button_gap)
        v.setOnClickListener {
            dialog.dismiss()
            b.action?.invoke()
        }
        v.clickOnDpadCenter()
        row.addView(v)
        v
    }
    // Three buttons can be wider than an upright phone: then one under the other, the main one on top.
    row.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
    val metrics = resources.displayMetrics
    if (row.measuredWidth > metrics.widthPixels - DIALOG_MARGINS_DP * metrics.density) stack(row, views, buttons)
    views.forEachIndexed { i, v ->
        v.nextFocusLeftId = views[if (i > 0) i - 1 else i].id
        v.nextFocusRightId = views[if (i < views.size - 1) i + 1 else i].id
    }
    val first = views.getOrNull(buttons.indexOfFirst { it.primary }.coerceAtLeast(0))
    dialog.setOnShowListener { first?.requestFocus() }
    return ButtonDialog(dialog, views)
}

/** What a dialog keeps free beside its buttons on a phone: the window's inset and our padding, both sides. */
private const val DIALOG_MARGINS_DP = 2 * (16 + 24)

private fun stack(row: LinearLayout, views: List<TextView>, buttons: List<DialogButton>) {
    row.orientation = LinearLayout.VERTICAL
    row.layoutParams = row.layoutParams.also { it.width = LinearLayout.LayoutParams.MATCH_PARENT }
    row.removeAllViews()
    val gap = row.resources.getDimensionPixelSize(R.dimen.dialog_button_gap)
    views.sortedByDescending { buttons[views.indexOf(it)].primary }.forEachIndexed { i, v ->
        val lp = v.layoutParams as LinearLayout.LayoutParams
        lp.width = LinearLayout.LayoutParams.MATCH_PARENT
        lp.marginStart = 0
        lp.topMargin = if (i > 0) gap else 0
        row.addView(v, lp)
    }
}

/** One button of an [inputDialog]; [action] gets the text as typed, after the dialog is dismissed. */
class InputButton(val label: CharSequence, val primary: Boolean = false, val action: ((String) -> Unit)? = null)

/**
 * A [buttonDialog] with one text box, which has the focus. Done on the keyboard is the primary button.
 * [setUp] sets what kind of text it takes.
 */
fun Activity.inputDialog(
    title: CharSequence,
    message: CharSequence?,
    buttons: List<InputButton>,
    setUp: EditText.() -> Unit
): ButtonDialog {
    val input = LayoutInflater.from(this).inflate(R.layout.dialog_field, LinearLayout(this), false) as EditText
    input.setUp()
    input.setSelection(input.text.length)
    val dialog = buttonDialog(
        title, message,
        buttons.map { b -> DialogButton(b.label, b.primary, b.action?.let { act -> { act(input.text.toString()) } }) },
        content = input
    )
    input.setOnEditorActionListener { _, _, event ->
        // Enter on a hardware keyboard comes as a key event, down and up: once is enough.
        if (event == null || event.action == KeyEvent.ACTION_DOWN) dialog.buttons[buttons.indexOfFirst { it.primary }.coerceAtLeast(0)].performClick()
        true
    }
    dialog.dialog.window?.setSoftInputMode(
        WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    )
    dialog.dialog.setOnShowListener { input.requestFocus() }
    return dialog
}

/** A shown-or-not [buttonDialog] plus its buttons (the progress dialog hides Cancel while verifying). */
class ButtonDialog(val dialog: AlertDialog, val buttons: List<TextView>) {
    fun show() = dialog.show()
    fun dismiss() = dialog.dismiss()
    val isShowing get() = dialog.isShowing
}
