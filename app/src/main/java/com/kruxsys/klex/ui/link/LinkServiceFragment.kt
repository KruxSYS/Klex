package com.kruxsys.klex.ui.link

import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.link.FieldKind
import com.kruxsys.klex.link.LinkException
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.link.LinkSpec
import com.kruxsys.klex.link.Linker
import com.kruxsys.klex.link.PhoneLinkServer
import com.kruxsys.klex.ui.PageScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.qrBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Link Seerr or Tautulli: the user's own server URL plus a sign-in method, typed with the remote or sent
 * from a phone ([PhoneLinkServer]). Both paths go through the same [Linker], so they check the same way.
 * Pushed over the current screen like Details; a successful link returns to it.
 */
class LinkServiceFragment : Fragment(), PhoneLinkServer.Listener, PageScreen {

    override val barTitle: CharSequence? get() = if (::spec.isInitialized) spec.title else null

    private lateinit var linker: Linker
    private lateinit var spec: LinkSpec
    private var method: String = ""
    private val chips = mutableListOf<Pair<String, TextView>>()
    private val inputs = mutableListOf<Pair<com.kruxsys.klex.link.LinkField, View>>()

    private lateinit var methodHint: TextView
    private lateinit var error: TextView
    private lateinit var submit: TextView
    private lateinit var phoneButton: TextView
    private lateinit var phonePanel: View
    private lateinit var phoneStatus: TextView

    private var server: PhoneLinkServer? = null
    private var countdown: Job? = null
    private var linking: Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_link_service, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val service = LinkService.of(arguments?.getString(ARG_SERVICE)) ?: LinkService.SEERR
        linker = browseHost.linker(service)
        spec = linker.spec
        browseHost.barChanged()
        val current = linker.currentValues()

        view.findViewById<TextView>(R.id.linkTitle).text = spec.title
        view.findViewById<TextView>(R.id.linkIntro).text = spec.intro
        view.findViewById<TextView>(R.id.linkCurrent).apply {
            val linked = linker.linkedAs
            isVisible = linked != null
            text = linked?.let { "Linked as $it. Linking again replaces it." }
        }
        methodHint = view.findViewById(R.id.linkMethodHint)
        error = view.findViewById(R.id.linkError)
        submit = view.findViewById(R.id.linkSubmit)
        phoneButton = view.findViewById(R.id.linkPhone)
        phonePanel = view.findViewById(R.id.phonePanel)
        phoneStatus = view.findViewById(R.id.phoneStatus)

        // Phones stack the panel under the form, both the full width (the box is centred on TV).
        if (resources.getInteger(R.integer.link_orientation) == LinearLayout.VERTICAL) {
            view.findViewById<View>(R.id.linkForm).layoutParams =
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            (phonePanel.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.MATCH_PARENT
        }

        buildMethods(view.findViewById(R.id.linkMethods), current[LinkSpec.FIELD_METHOD])
        buildFields(view.findViewById(R.id.linkFields), inflater = LayoutInflater.from(view.context), current)
        showMethod(method)

        submit.setOnClickListener { linkFromTv() }
        submit.clickOnDpadCenter()
        if (phoneLinkAllowed) {
            phoneButton.setOnClickListener { togglePhone() }
            phoneButton.clickOnDpadCenter()
        } else {
            // ✅ Phones and tablets: the user is already on a handheld, so there is no "Link from phone" button,
            // no panel and no LAN server. Gone (not invisible), so the Link button row and form close up.
            phoneButton.isGone = true
            phoneButton.isFocusable = false
            phonePanel.isGone = true
        }

        // Start on the first empty field (the URL on a fresh link), else on Link.
        view.post {
            val firstEmpty = inputs.firstOrNull { (f, v) -> f.shownFor(method) && (v as EditText).text.isNullOrEmpty() }?.second
            (firstEmpty ?: submit).requestFocus()
        }
    }

    private fun buildMethods(row: LinearLayout, currentMethod: String?) {
        method = currentMethod?.takeIf { m -> spec.methods.any { it.id == m } } ?: spec.methods.firstOrNull()?.id.orEmpty()
        row.isVisible = spec.methods.size > 1
        if (spec.methods.size <= 1) return
        val height = resources.getDimensionPixelSize(R.dimen.chip_height)
        val gap = (resources.displayMetrics.density * 10).toInt()
        for ((i, m) in spec.methods.withIndex()) {
            val chip = TextView(requireContext(), null, 0, R.style.Widget_Plex_Chip).apply {
                text = m.label
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height).apply {
                    if (i > 0) marginStart = gap
                }
                setOnClickListener { showMethod(m.id) }
                clickOnDpadCenter()
            }
            chips += m.id to chip
            row.addView(chip)
        }
    }

    private fun buildFields(container: LinearLayout, inflater: LayoutInflater, current: Map<String, String>) {
        for (field in spec.fields) {
            val item = inflater.inflate(R.layout.item_link_field, container, false)
            item.findViewById<TextView>(R.id.fieldLabel).text = field.label
            val input = item.findViewById<EditText>(R.id.fieldInput)
            input.hint = field.hint
            input.inputType = when {
                field.kind == FieldKind.PASSWORD -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                // ✅ A readable secret (API key) as a visible password: the TV keyboard showed it as a
                // suggestion (and would learn it) with plain text + NO_SUGGESTIONS.
                field.secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                field.kind == FieldKind.URL -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                field.kind == FieldKind.EMAIL -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            input.imeOptions = input.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            // ✅ The TV keyboard stayed up over the buttons once focus moved off the fields: it goes with them.
            input.setOnFocusChangeListener { v, hasFocus ->
                if (!hasFocus) v.post { if (activity?.currentFocus !is EditText) hideKeyboard(v) }
            }
            // Next on the last field shown goes to Link (and closes the keyboard).
            input.setOnEditorActionListener { v, actionId, _ ->
                val last = inputs.lastOrNull { (f, _) -> f.shownFor(method) }?.second
                if (v === last && (actionId == EditorInfo.IME_ACTION_NEXT || actionId == EditorInfo.IME_ACTION_DONE)) {
                    hideKeyboard(v)
                    submit.requestFocus()
                    true
                } else false
            }
            // Secrets are never prefilled; the URL and user name are.
            if (!field.secret) current[field.name]?.let { input.setText(it) }
            item.tag = field.name
            inputs += field to input
            container.addView(item)
        }
    }

    private fun showMethod(id: String) {
        method = id
        chips.forEach { (mid, chip) -> chip.isActivated = mid == id }
        val hint = spec.methods.firstOrNull { it.id == id }?.hint
        methodHint.text = hint
        methodHint.isVisible = !hint.isNullOrEmpty()
        inputs.forEach { (f, input) -> (input.parent as View).isVisible = f.shownFor(id) }
        error.isVisible = false
    }

    private fun hideKeyboard(v: View) {
        v.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun values(): Map<String, String> = buildMap {
        put(LinkSpec.FIELD_METHOD, method)
        inputs.filter { (f, _) -> f.shownFor(method) }
            .forEach { (f, v) -> put(f.name, (v as EditText).text?.toString()?.trim().orEmpty()) }
    }

    private fun linkFromTv() {
        if (linking?.isActive == true) return
        showStatus("Checking…", isError = false)
        submit.isEnabled = false
        linking = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val linkedAs = linker.link(values())
                linked(linkedAs)
            } catch (e: LinkException) {
                showStatus(e.message ?: "That didn't work.", isError = true)
                submit.isEnabled = true
                submit.requestFocus()
            }
        }
    }

    private fun showStatus(text: String, isError: Boolean) {
        error.text = text
        error.setTextColor(requireContext().getColor(if (isError) R.color.status_refused else R.color.text_secondary))
        error.isVisible = true
    }

    private fun linked(linkedAs: String) {
        stopPhone()
        browseHost.showMessage("Linked as $linkedAs")
        browseHost.settingsChanged()
        if (isAdded) requireActivity().onBackPressedDispatcher.onBackPressed()
    }

    // ------------------- Link from phone -------------------

    /** `R.bool.link_from_phone`: true only on TV (`values-television`). */
    private val phoneLinkAllowed: Boolean get() = resources.getBoolean(R.bool.link_from_phone)

    private fun togglePhone() {
        if (server != null) { stopPhone(); return }
        if (!phoneLinkAllowed) return
        val address = PhoneLinkServer.lanAddress(requireContext())
        if (address == null) {
            showStatus("The TV has no network address to share. Connect it to your home network and try again.", isError = true)
            return
        }
        val s = PhoneLinkServer(linker, this)
        viewLifecycleOwner.lifecycleScope.launch {
            val started = runCatching { withContext(Dispatchers.IO) { s.start(address) } }
            if (started.isFailure || !isAdded) {
                s.stop()
                if (isAdded) showStatus("Couldn't open a port for your phone. Type the details here instead.", isError = true)
                return@launch
            }
            server = s
            val url = s.url.orEmpty()
            val size = resources.getDimensionPixelSize(R.dimen.link_qr_size)
            val qr = withContext(Dispatchers.Default) { qrBitmap(url, size) }
            view?.findViewById<ImageView>(R.id.phoneQr)?.setImageBitmap(qr)
            view?.findViewById<TextView>(R.id.phoneUrl)?.text = url.substringBefore("?c=")
            view?.findViewById<TextView>(R.id.phoneCode)?.text = s.code
            phonePanel.isVisible = true
            phoneButton.text = getString(R.string.link_phone_stop)
            startCountdown()
        }
    }

    private fun startCountdown() {
        countdown?.cancel()
        val endsAt = SystemClock.elapsedRealtime() + PhoneLinkServer.TIMEOUT_MS
        countdown = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val left = ((endsAt - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
                phoneStatus.text = getString(R.string.link_phone_waiting, left / 60, left % 60)
                if (left == 0L) break
                delay(1000)
            }
        }
    }

    private fun stopPhone() {
        server?.stop()
        server = null
        countdown?.cancel()
        if (view != null) {
            phonePanel.isVisible = false
            phoneButton.text = getString(R.string.link_phone_start)
        }
    }

    override fun onPhoneLinked(linkedAs: String) {
        server = null
        if (isAdded && view != null) linked(linkedAs)
    }

    override fun onPhoneLinkStopped(reason: String) {
        server = null
        if (view == null) return
        stopPhone()
        showStatus(reason, isError = true)
    }

    override fun onDestroyView() {
        // Leaving the screen always closes the port.
        server?.stop()
        server = null
        countdown?.cancel()
        inputs.clear()
        chips.clear()
        super.onDestroyView()
    }

    companion object {
        private const val ARG_SERVICE = "service"

        fun newInstance(service: LinkService) = LinkServiceFragment().apply {
            arguments = bundleOf(ARG_SERVICE to service.id)
        }

    }
}
