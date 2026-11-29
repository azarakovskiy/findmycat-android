package com.findmycat.app

import android.app.Activity
import android.app.AlertDialog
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
    private var activeDialog: AlertDialog? = null
    private var nearby: NearbyPanel? = null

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
        rememberDrafts()
        outState.putString("endpoint", endpointDraft)
        outState.putString("email", emailDraft)
        outState.putBoolean("editingEndpoint", editingEndpoint)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        rememberDrafts()
        foreground = false
        epoch++
        app.session.stopLive()
        home?.pause()
        nearby?.pause()
        findViewById<EditText>(R.id.password)?.text?.clear()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        home?.resume()
        nearby?.resume()
        // A stopped owner's queued live callback can be dropped after it changed session state.
        if (!busy) render(app.session.state)
    }

    override fun onDestroy() {
        nearby?.close(); nearby = null
        activeDialog?.dismiss(); activeDialog = null
        home?.close(); home = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 20) home?.locationResult(grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
        else nearby?.permissionResult()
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
        if (home != null) render(app.session.state)
        else {
            content.removeAllViews()
            text(getString(R.string.loading))
        }
        // ponytail: one process-owned I/O queue; no Activity or network work runs on the UI thread.
        app.io.execute {
            action()
            runOnUiThread {
                busy = false
                updateOperationControls()
                if (foreground && !isDestroyed && !isFinishing) render(app.session.state)
            }
        }
    }

    private fun render(result: SessionState, manageLive: Boolean = true) {
        if (editingEndpoint && findViewById<View>(R.id.endpoint) != null) {
            updateOperationControls()
            return
        }
        val state = if (editingEndpoint) SessionState.Setup() else result
        if (state is SessionState.Home) {
            emailDraft = null
            val view = home ?: HomeView(this, app, homeSaved,
                { runOperation { app.session.refresh() } }, {
                    editingEndpoint = true
                    render(SessionState.Setup())
                }, ::homeAction).also { home = it; setContentView(it); if (foreground) it.resume() }
            view.update(if (busy) state.copy(connection = CloudConnection.STALE, message = "Refreshing cloud data…") else state)
            val scope = app.session.accountScope()
            view.actionMessage(app.accountNotice?.takeIf { it.first == scope }?.second.orEmpty())
            if (!busy && scope != null) reconcileAssociations(scope, state.devices)
            updateOperationControls()
            if (manageLive && !busy) beginLive()
            return
        }
        app.session.stopLive()
        home?.let { homeSaved = it.save(); it.close(); home = null
            activeDialog?.dismiss(); activeDialog = null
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
        updateOperationControls()
    }

    private fun updateOperationControls() {
        // Editing and Back stay available. Submissions wait for the current operation.
        for (id in listOf(R.id.refresh, R.id.save_endpoint, R.id.sign_in, R.id.retry_session,
            R.id.add_tracker, R.id.reset_associations, R.id.edit_tracker, R.id.remove_tracker, R.id.find_tracker,
            R.id.ping_tracker, R.id.lost_tracker, R.id.remote_settings)) {
            findViewById<View>(id)?.isEnabled = !busy
        }
    }

    private fun homeAction(action: String, device: Device?) {
        if (busy) { home?.actionMessage("Wait for the current operation to finish."); return }
        val scope = requireAccountScope() ?: return
        when (action) {
            "add" -> showNearby(null)
            "find" -> showNearby(device)
            "edit" -> showDeviceForm(device)
            "reset_associations" -> {
                activeDialog = AlertDialog.Builder(this).setTitle("Reset Bluetooth associations?")
                    .setMessage("Clear this account's saved and pending radio associations. Cloud trackers stay unchanged. Use Find to associate them again.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Reset") { _, _ ->
                        busy = true; updateOperationControls()
                        app.io.execute {
                            val message = try {
                                app.associations.clear(scope)
                                "Bluetooth associations cleared. Use Find to associate a tracker again. Cloud trackers are unchanged."
                            } catch (_: Exception) { "Could not clear Bluetooth associations. Retry or check secure storage." }
                            app.accountNotice = scope to message
                            runOnUiThread {
                                busy = false
                                if (foreground && !isDestroyed && !isFinishing) render(app.session.state)
                                updateOperationControls()
                            }
                        }
                    }.show()
            }
            "remove" -> if (device != null) {
                activeDialog = AlertDialog.Builder(this).setTitle("Remove tracker")
                    .setMessage("Remove ${device.name} from your account?")
                    .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                        mutateDevice(scope, { app.session.removeDevice(device.id) }, {
                            try { app.associations.remove(scope, device.id); null }
                            catch (_: Exception) { "Local association cleanup failed. Refresh to retry cleanup." }
                        }) {}
                    }.show()
            }
            "remote_settings" -> {
                busy = true; updateOperationControls()
                app.io.execute {
                    val commands = app.createRemoteCommands(scope)
                    runOnUiThread {
                        busy = false; updateOperationControls()
                        if (foreground && !isDestroyed && app.session.accountScope() == scope) {
                            val dialog = AlertDialog.Builder(this).setTitle("Remote command settings").setNegativeButton("Close", null).create()
                            val panel = RemoteSettingsPanel(this, commands) { dialog.dismiss() }
                            dialog.setView(panel)
                            dialog.setOnDismissListener { panel.close() }
                            activeDialog = dialog; dialog.show()
                        }
                    }
                }
            }
            "ping", "lost" -> if (device != null) {
                busy = true; updateOperationControls()
                app.accountNotice = scope to "Sending $action request…"
                home?.actionMessage(app.accountNotice!!.second)
                app.io.execute {
                    val message = try { app.createRemoteCommands(scope).send(device.uniqueId, action) }
                    catch (_: Exception) { "Remote command failed. Check configuration and connection." }
                    app.accountNotice = scope to message
                    runOnUiThread {
                        busy = false; updateOperationControls()
                        if (foreground && !isDestroyed && !isFinishing) render(app.session.state)
                    }
                }
            }
        }
    }

    private fun showNearby(device: Device?) {
        val scope = requireAccountScope() ?: return
        activeDialog?.dismiss()
        val dialog = AlertDialog.Builder(this).setTitle(if (device == null) "Add tracker" else "Find ${device.name}")
            .setNegativeButton("Close", null).apply {
                if (device == null) setNeutralButton("Enter tracker ID") { _, _ -> showDeviceForm(null, fromScan = true) }
            }.create()
        val panel = NearbyPanel(this, app, scope, device, { radioId ->
            dialog.dismiss()
            showDeviceForm(null, radioId, true)
        }, { dialog.dismiss() }, associations = app.associations)
        nearby = panel
        dialog.setView(panel)
        dialog.setOnDismissListener { panel.close(); if (nearby === panel) nearby = null }
        activeDialog = dialog; dialog.show()
        if (foreground) panel.resume()
    }

    private fun showDeviceForm(device: Device?, radioId: String? = null, fromScan: Boolean = false) {
        val scope = requireAccountScope() ?: return
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 8, 24, 8) }
        fun input(id: Int, title: String, value: String): EditText {
            form.addView(TextView(this).apply { text = title; labelFor = id })
            return EditText(this).apply {
                this.id = id; hint = title; isSingleLine = true; isSaveEnabled = false; setText(value)
                form.addView(this)
            }
        }
        val name = input(R.id.tracker_name, "Tracker name", device?.name.orEmpty())
        val uniqueId = input(R.id.tracker_unique_id, "Backend unique ID (from your tracker configuration)", device?.uniqueId.orEmpty())
        val emoji = input(R.id.tracker_emoji, "Emoji", device?.emoji ?: "🐈")
        val error = TextView(this).apply { id = R.id.tracker_form_error; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        form.addView(error)
        val dialog = AlertDialog.Builder(this).setTitle(if (device == null) "Add tracker details" else "Edit tracker")
            .setView(ScrollView(this).apply { addView(form) }).setPositiveButton("Save", null)
            .setNegativeButton("Cancel") { _, _ -> if (fromScan) showNearby(null) }.create()
        dialog.setOnCancelListener { if (fromScan && !isDestroyed && !isFinishing) showNearby(null) }
        activeDialog = dialog; dialog.show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply { id = R.id.save_tracker }
        save.setOnClickListener {
            if (busy) { error.text = "Wait for the current operation to finish."; return@setOnClickListener }
            val title = name.text.toString(); val id = uniqueId.text.toString(); val icon = emoji.text.toString()
            save.isEnabled = false
            mutateDevice(scope, { app.session.saveDevice(device?.id, title, id, icon) }, {
                if (radioId == null) null else try {
                    app.associations.putPending(scope, id, radioId)
                    val snapshot = (app.session.state as? SessionState.Home)?.devices
                    if (snapshot != null && app.session.accountScope() == scope) app.associations.reconcile(scope, snapshot)
                    if (snapshot?.singleOrNull { it.uniqueId == id } == null)
                        "Bluetooth association is pending. A successful cloud reload will complete it." else null
                } catch (_: Exception) { "Bluetooth association is incomplete. Associate again from Find." }
            }) { accepted ->
                save.isEnabled = true
                if (accepted) {
                    dialog.dismiss()
                } else {
                    error.text = when (val state = app.session.state) {
                        is SessionState.Home -> state.message ?: "The tracker was not saved. Retry."
                        is SessionState.Login -> state.message ?: "Sign in again."
                        is SessionState.Setup -> state.message ?: "Check cloud setup."
                    }
                }
            }
        }
    }

    private fun mutateDevice(scope: String, action: () -> SessionState, acceptedOnIo: () -> String?,
                             completed: (Boolean) -> Unit) {
        if (busy) return
        epoch++; app.session.stopLive(); busy = true; updateOperationControls()
        app.accountNotice = null
        app.io.execute {
            val state = action()
            val accepted = app.session.mutationAccepted
            // Durable work and the outcome belong to the account, not this Activity's lifetime.
            val warning = if (accepted) acceptedOnIo() else null
            val message = when (state) {
                is SessionState.Home -> state.message
                is SessionState.Login -> state.message
                is SessionState.Setup -> state.message
            }
            app.accountNotice = scope to listOfNotNull(
                if (accepted) "Cloud accepted the device change." else null,
                message ?: if (!accepted) "The device change was not accepted. Retry." else null,
                warning).joinToString("\n")
            runOnUiThread {
                busy = false
                if (!isDestroyed && !isFinishing) {
                    if (foreground) render(app.session.state)
                    completed(accepted)
                    updateOperationControls()
                }
            }
        }
    }

    private fun requireAccountScope(): String? {
        val scope = app.session.accountScope()
        if (scope == null) runOperation { app.session.refresh() }
        return scope
    }

    private fun reconcileAssociations(scope: String, devices: List<Device>) {
        app.io.execute {
            // Drop a captured snapshot if newer queued work changed the account or its device list.
            if (app.session.accountScope() != scope ||
                (app.session.state as? SessionState.Home)?.devices !== devices) return@execute
            try { app.associations.reconcile(scope, devices) }
            catch (_: Exception) {
                val warning = "Local Bluetooth associations could not be updated. Refresh to retry."
                val previous = app.accountNotice?.takeIf { it.first == scope }?.second
                app.accountNotice = scope to if (previous == null) warning
                    else if (warning in previous) previous else "$previous\n$warning"
                runOnUiThread {
                    if (foreground && !isDestroyed && !isFinishing && app.session.accountScope() == scope)
                        home?.actionMessage(app.accountNotice?.takeIf { it.first == scope }?.second.orEmpty())
                }
            }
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

    private fun rememberDrafts() {
        findViewById<EditText>(R.id.endpoint)?.let { endpointDraft = it.text.toString() }
        findViewById<EditText>(R.id.email)?.let { emailDraft = it.text.toString() }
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
            setOnClickListener { if (isEnabled) action() }
        })
    }
}
