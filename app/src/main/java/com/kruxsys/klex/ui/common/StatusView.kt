package com.kruxsys.klex.ui.common

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter

/**
 * A screen's loading / empty / error state: one line of text, plus a Retry button for errors.
 * `text = …` shows a plain message (empty hides the view); [showError] adds Retry and moves focus
 * to it when it appears, so a failed screen never leaves the remote with nothing to press.
 */
class StatusView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private val message: TextView
    private val retry: TextView
    private var onRetry: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundResource(R.drawable.status_panel)
        val pad = resources.getDimensionPixelSize(R.dimen.status_panel_padding)
        setPadding(pad, pad, pad, pad)
        LayoutInflater.from(context).inflate(R.layout.view_status, this, true)
        message = findViewById(R.id.statusMessage)
        retry = findViewById(R.id.statusRetry)
        retry.setOnClickListener { onRetry?.invoke() }
        retry.clickOnDpadCenter()
        visibility = GONE
    }

    /** A plain message (no Retry); empty or null hides the whole view. */
    var text: CharSequence?
        get() = message.text
        set(value) {
            onRetry = null
            retry.isVisible = false
            message.text = value
            isVisible = !value.isNullOrEmpty()
        }

    /** Whether Retry is up (the screen is in its error state). */
    val isShowingError: Boolean get() = isVisible && retry.isVisible

    /**
     * [text] with a Retry button that calls [retryAction]. Focus moves to Retry only when the error
     * appears, so a repeated error (a poll failing again) doesn't pull focus back from the menu; with [takeFocus]
     * off it stays where it is (an error in one part of a page).
     */
    fun showError(text: CharSequence, takeFocus: Boolean = true, retryAction: () -> Unit) =
        showAction(text, context.getString(R.string.status_retry), takeFocus, retryAction)

    /**
     * [text] with a button labelled [label] (e.g. "Link" for a service that isn't set up), focused when it
     * appears, like [showError].
     */
    fun showAction(text: CharSequence, label: CharSequence, takeFocus: Boolean = true, action: () -> Unit) {
        val appearing = !isShowingError || retry.text.toString() != label.toString()
        message.text = text
        onRetry = action
        retry.text = label
        retry.isVisible = true
        isVisible = true
        if (appearing && takeFocus) retry.post { if (retry.isShown) retry.requestFocus() }
    }
}
