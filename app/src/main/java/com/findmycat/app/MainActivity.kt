package com.findmycat.app

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private val app get() = application as FindMyCatApp
    private lateinit var content: LinearLayout
    private var endpointDraft = ""
    private var emailDraft: String? = null
    private var editingEndpoint = false
    private var home: HomeView? = null
    private var homeSaved: Bundle? = null
    @Volatile private var foreground = false
    @Volatile private var epoch = 0L
    private var busy = false
    private var renderOnStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        endpointDraft = savedInstanceState?.getString("endpoint") ?: ""
        emailDraft = savedInstanceState?.getString("email")
        editingEndpoint = savedInstanceState?.getBoolean("editingEndpoint") ?: false
        homeSaved = savedInstanceState?.getBundle("home")
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { navigateBack() }
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(padding + insets.systemWindowInsetLeft, padding + insets.systemWindowInsetTop,
                    padding + insets.systemWindowInsetRight, padding + insets.systemWindowInsetBottom)
                insets
            }
        }
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(content) })
        runOperation { app.session.restore() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("home", home?.save() ?: homeSaved)
        findViewById<EditText>(R.id.endpoint)?.let { endpointDraft = it.text.toString() }
        findViewById<EditText>(R.id.email)?.let { emailDraft = it.text.toString() }
        outState.putString("endpoint", endpointDraft)
        outState.putString("email", emailDraft)
        outState.putBoolean("editingEndpoint", editingEndpoint)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        foreground = false
        epoch++
        app.session.stopLive()
        home?.pause()
        findViewById<EditText>(R.id.password)?.text?.clear()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        home?.resume()
        if (!busy && renderOnStart) {
            renderOnStart = false
            render(app.session.state)
        } else if (!busy && app.session.state is SessionState.Home && !editingEndpoint) {
            render((app.session.state as SessionState.Home).copy(connection = CloudConnection.STALE))
        }
    }

    override fun onDestroy() {
        home?.close(); home = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 20) home?.locationResult(grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }

    @Deprecated("Native Back is retained for API 26 compatibility")
    override fun onBackPressed() = navigateBack()

    private fun navigateBack() {
        if (editingEndpoint) { editingEndpoint = false; render(app.session.state) }
        else finish()
    }

    private fun runOperation(action: () -> SessionState) {
        if (busy) return
        epoch++
        app.session.stopLive()
        busy = true
        home?.let { view ->
            (app.session.state as? SessionState.Home)?.let { view.update(it.copy(connection = CloudConnection.STALE, message = "Refreshing cloud data…")) }
            findViewById<View>(R.id.refresh)?.isEnabled = false
        }
        if (home == null) {
            content.removeAllViews()
            text(getString(R.string.loading))
        }
        // ponytail: one process-owned I/O queue; no Activity or network work runs on the UI thread.
        app.io.execute {
            val next = action()
            runOnUiThread {
                busy = false
                findViewById<View>(R.id.refresh)?.isEnabled = true
                if (foreground && !isDestroyed && !isFinishing) render(next)
                else if (!isDestroyed && !isFinishing) renderOnStart = true
            }
        }
    }

    private fun render(result: SessionState, manageLive: Boolean = true) {
        val state = if (editingEndpoint) SessionState.Setup() else result
        if (state is SessionState.Home) {
            emailDraft = null
            val view = home ?: HomeView(this, app, homeSaved,
                { runOperation { app.session.refresh() } }, {
                    editingEndpoint = true
                    render(SessionState.Setup())
                }).also { home = it; setContentView(it); if (foreground) it.resume() }
            view.update(state)
            if (manageLive) beginLive()
            return
        }
        app.session.stopLive()
        home?.let { homeSaved = it.save(); it.close(); home = null
            (content.parent as? android.view.ViewGroup)?.removeView(content)
            setContentView(ScrollView(this).apply { isFillViewport = true; addView(content) })
        }
        if (!editingEndpoint) homeSaved = null
        content.removeAllViews()
        when (state) {
            is SessionState.Setup -> {
                heading(R.string.setup)
                text(getString(R.string.setup_help))
                message(state.message)
                val endpoint = field(R.id.endpoint, R.string.endpoint, endpointDraft, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
                button(R.id.save_endpoint, R.string.save_endpoint) {
                    endpointDraft = endpoint.text.toString()
                    homeSaved = null
                    editingEndpoint = false
                    runOperation { app.session.configure(endpointDraft) }
                }
            }
            is SessionState.Login -> {
                heading(R.string.sign_in)
                endpointDraft = state.endpoint
                text(state.endpoint)
                message(state.message)
                val email = field(R.id.email, R.string.email, emailDraft ?: state.email,
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
                val password = field(R.id.password, R.string.password, "",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
                password.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                button(R.id.sign_in, R.string.sign_in) {
                    emailDraft = email.text.toString()
                    val secret = password.text.toString()
                    password.text.clear()
                    runOperation { app.session.login(emailDraft.orEmpty(), secret) }
                }
                button(R.id.retry_session, R.string.retry_session) { runOperation { app.session.restore() } }
                button(R.id.change_endpoint, R.string.change_endpoint) {
                    emailDraft = email.text.toString()
                    editingEndpoint = true
                    render(SessionState.Setup())
                }
            }
            is SessionState.Home -> error("Home is rendered above")
        }
    }

    private fun beginLive() {
        val owner = epoch
        app.io.execute {
            if (foreground && owner == epoch && !isDestroyed) app.session.startLive(app.io) { next ->
                runOnUiThread { if (foreground && owner == epoch && !isDestroyed && !isFinishing) render(next, false) }
            }
        }
    }

    private fun heading(resource: Int) {
        text(getString(resource)).apply {
            textSize = 28f
            if (android.os.Build.VERSION.SDK_INT >= 28) setAccessibilityHeading(true)
        }
    }
    private fun message(value: String?) {
        value?.let { text(it).accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    }
    private fun text(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 18f
        setPadding(0, 12, 0, 12)
        content.addView(this)
    }
    private fun field(viewId: Int, label: Int, value: String, kind: Int): EditText {
        val caption = text(getString(label)).apply { labelFor = viewId }
        return EditText(this).apply {
            id = viewId
            hint = caption.text
            inputType = kind
            isSingleLine = true
            isSaveEnabled = false
            setText(value)
            content.addView(this)
        }
    }
    private fun button(viewId: Int, label: Int, action: () -> Unit) {
        content.addView(Button(this).apply {
            id = viewId
            setText(label)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setOnClickListener { action() }
        })
    }
}
