package com.devicesync

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Classic-view version of the sync screen. It is used when Compose cannot be
 * loaded at runtime, so it deliberately has no Compose imports. The feature
 * set matches the Compose screen minus the device picker.
 */
class ClassicSyncScreen(private val activity: Activity) {

    private val handler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var swappingDialog = false
    private var poller: Runnable? = null
    private var generation = 0

    fun show() {
        DeviceSyncPlugin.currentActivity = activity
        showHome()
    }

    // ---------------------------------------------------------------- screens

    private fun showHome() {
        val layout = container()
        layout.addView(title("Device Sync"))
        layout.addView(body("Sync plugins, watch history and bookmarks between two devices on the same Wi-Fi."))

        when {
            SyncSession.isHosting -> {
                layout.addView(body("Hosting with code ${SyncSession.code}."))
                layout.addView(button("Show code") { showHosting() })
                layout.addView(button("Stop hosting") {
                    SyncSession.stop()
                    showHome()
                })
            }

            SyncSession.role == SyncSession.Role.GUEST && SyncSession.peerName != null -> {
                layout.addView(body("Connected to ${SyncSession.peerName}."))
                layout.addView(button("Open sync") {
                    showConnected(
                        SyncSession.peerName ?: "device",
                        SyncSession.peerAddress ?: "",
                        isHost = false,
                    )
                })
                layout.addView(button("Disconnect") {
                    SyncSession.stop()
                    showHome()
                })
            }

            else -> {
                layout.addView(button("Host this device") { startHosting() })
                layout.addView(button("Join a device") { showJoin() })
                layout.addView(button("Cloud Sync (GitHub)") { showCloud() })
            }
        }

        layout.addView(body("Both devices need DeviceSync installed. Either one can host."))
        replace(layout)
    }

    private fun startHosting() {
        val code = SyncSession.host()
        if (code == null) {
            showMessage("Could not start the local server. Another app may be using the port.")
            return
        }
        showHosting()
    }

    private fun showHosting() {
        val code = SyncSession.code ?: return showHome()

        val layout = container()
        layout.addView(title("Hosting"))
        layout.addView(body("Enter this code on the other device:"))
        layout.addView(codeView(code))

        val address = SyncSession.hostAddress
        if (address != null) {
            layout.addView(body("Or type this address there: $address:${SyncSession.hostPort}"))
        }

        val status = body("Waiting for a device to connect...")
        layout.addView(status)
        layout.addView(body("The code expires after two minutes."))
        layout.addView(button("New code") { startHosting() })
        layout.addView(button("Stop hosting") {
            SyncSession.stop()
            showHome()
        })
        layout.addView(button("Back") { showHome() })

        replace(layout)
        startPeerPolling(status)
    }

    private fun showJoin() {
        val layout = container()
        layout.addView(title("Join"))
        layout.addView(body("Enter the ${SyncSession.PAIR_CODE_LENGTH}-digit code shown on the other device."))

        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(SyncSession.PAIR_CODE_LENGTH))
            hint = "000000"
            gravity = Gravity.CENTER
            textSize = 26f
            setPadding(0, 24, 0, 24)
        }
        layout.addView(input)

        layout.addView(body("Optional: the other device's IP address, if automatic search fails."))
        val ipInput = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "192.168.1.50"
            textSize = 16f
        }
        layout.addView(ipInput)

        val status = body("")
        layout.addView(status)

        layout.addView(button("Find & connect") {
            val code = input.text.toString().trim()
            if (!code.matches(Regex("\\d{${SyncSession.PAIR_CODE_LENGTH}}"))) {
                status.text = "Enter exactly ${SyncSession.PAIR_CODE_LENGTH} digits."
                return@button
            }

            val manualHost = ipInput.text.toString().trim().ifBlank { null }
            if (manualHost != null && SyncSession.parseHost(manualHost) == null) {
                status.text = "Enter a valid address, for example 192.168.1.50"
                return@button
            }

            status.text = "Searching the network..."
            input.isEnabled = false
            ipInput.isEnabled = false

            Thread {
                val result = SyncSession.join(code, manualHost) { message ->
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) status.text = message
                    }
                }
                activity.runOnUiThread {
                    when (result) {
                        is SyncSession.JoinResult.Success ->
                            showConnected(result.name, result.address, isHost = false)

                        is SyncSession.JoinResult.Failure -> {
                            input.isEnabled = true
                            ipInput.isEnabled = true
                            status.text = result.reason
                        }
                    }
                }
            }.start()
        })

        layout.addView(button("Back") { showHome() })
        replace(layout)
    }

    private fun showConnected(name: String, address: String, isHost: Boolean) {
        val layout = container()
        layout.addView(title("Connected"))
        layout.addView(
            body(
                "Paired with $name" + if (address.isNotBlank()) " ($address)" else ""
            )
        )

        val own = SyncData.inventory()
        layout.addView(body("This device: ${own.describe()}"))

        val statusView = body(SyncSession.syncStatus.ifBlank { "" })
        layout.addView(statusView)

        if (isHost) {
            layout.addView(body("Waiting for the other device to start the sync. Keep this screen open."))
            layout.addView(button("Disconnect") {
                if (SyncSession.syncing) return@button
                SyncSession.stop()
                showHome()
            })

            replace(layout)
            startSyncPolling(statusView)
            return
        }

        val peerLine = body("Checking the other device...")
        layout.addView(peerLine)

        val pluginsBox = checkBox("Plugins and repositories", true)
        val settingsBox = checkBox("Plugin settings", true)
        val historyBox = checkBox("Watch history", true)
        val bookmarksBox = checkBox("Bookmarks", true)
        layout.addView(pluginsBox)
        layout.addView(settingsBox)
        layout.addView(historyBox)
        layout.addView(bookmarksBox)

        layout.addView(button("Start sync") {
            val scope = SyncScope(
                plugins = pluginsBox.isChecked,
                history = historyBox.isChecked,
                bookmarks = bookmarksBox.isChecked,
                pluginSettings = settingsBox.isChecked,
            )
            if (!scope.any) {
                statusView.text = "Pick at least one thing to sync."
                return@button
            }

            pluginsBox.isEnabled = false
            settingsBox.isEnabled = false
            historyBox.isEnabled = false
            bookmarksBox.isEnabled = false
            statusView.text = "Starting..."

            SyncSession.startGuestSync(activity, scope) { result ->
                statusView.text = result.summary()
                pluginsBox.isEnabled = true
                settingsBox.isEnabled = true
                historyBox.isEnabled = true
                bookmarksBox.isEnabled = true
            }
        })

        layout.addView(button("Disconnect") {
            if (SyncSession.syncing) return@button
            SyncSession.stop()
            showHome()
        })

        replace(layout)
        startSyncPolling(statusView)
        loadPeerInventory(peerLine)
    }

    private fun showMessage(message: String) {
        val layout = container()
        layout.addView(title("Device Sync"))
        layout.addView(body(message))
        layout.addView(button("Back") { showHome() })
        replace(layout)
    }

    private fun showCloud() {
        val account = GitHubSync.accountState(activity)
        val layout = container()
        layout.addView(title("Cloud Sync (GitHub)"))

        if (!account.signedIn) {
            layout.addView(
                body(
                    "Privacy & Setup Guide:\n" +
                        "- Stored only in one private repo (${GitHubAuth.REPO_NAME}) inside your own GitHub account.\n" +
                        "- Quick Login shows a code + QR for phone/TV. If busy, use Create GitHub Token below."
                )
            )
            val status = body("")
            layout.addView(status)

            val qrView = ImageView(activity).apply {
                visibility = View.GONE
                val pad = (8 * activity.resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                setBackgroundColor(Color.WHITE)
            }
            layout.addView(qrView)

            val openAuthBtn = button("Open GitHub & copy code") {}.apply {
                visibility = View.GONE
            }
            layout.addView(openAuthBtn)

            layout.addView(button("Quick GitHub Sign-in (Code / QR)") {
                status.text = "Requesting code..."
                Thread {
                    val res = GitHubAuth.startDeviceFlow()
                    activity.runOnUiThread {
                        res.fold(
                            onSuccess = { flow ->
                                val targetUrl = flow.verificationUriComplete ?: flow.verificationUri
                                status.text = "Enter ${flow.userCode} at ${flow.verificationUri} (or scan QR below)"
                                runCatching { qrView.setImageBitmap(QrCode.toBitmap(targetUrl, moduleScale = 7, quietModules = 3)) }
                                    .onSuccess { qrView.visibility = View.VISIBLE }
                                openAuthBtn.visibility = View.VISIBLE
                                openAuthBtn.setOnClickListener {
                                    runCatching {
                                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("GitHub code", flow.userCode))
                                        Toast.makeText(activity, "Code ${flow.userCode} copied", Toast.LENGTH_SHORT).show()
                                    }
                                    runCatching {
                                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                                    }
                                }
                                Thread {
                                    var interval = flow.intervalSeconds
                                    val deadline = System.currentTimeMillis() + flow.expiresInSeconds * 1000L
                                    while (System.currentTimeMillis() < deadline) {
                                        Thread.sleep(interval * 1000L)
                                        when (val poll = GitHubAuth.pollDeviceFlow(activity, flow)) {
                                            is GitHubSync.AuthPollResult.Authorized -> {
                                                activity.runOnUiThread { showCloud() }
                                                return@Thread
                                            }
                                            is GitHubSync.AuthPollResult.SlowDown -> interval = poll.intervalSeconds
                                            is GitHubSync.AuthPollResult.Failed -> {
                                                activity.runOnUiThread { status.text = poll.reason }
                                                return@Thread
                                            }
                                            is GitHubSync.AuthPollResult.Pending -> Unit
                                        }
                                    }
                                }.apply { isDaemon = true }.start()
                            },
                            onFailure = { status.text = it.message ?: "Failed to start login" },
                        )
                    }
                }.apply { isDaemon = true }.start()
            })

            layout.addView(button("Open GitHub to create token (Unlimited)") {
                runCatching {
                    qrView.setImageBitmap(QrCode.toBitmap(GitHubAuth.PAT_NEW_URL, moduleScale = 6, quietModules = 3))
                    qrView.visibility = View.VISIBLE
                }
                val opened = runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GitHubAuth.PAT_NEW_URL)))
                    true
                }.getOrDefault(false)
                if (!opened) {
                    status.text = "Scan the QR code on your phone to create a token with 'repo' scope."
                }
            })

            val patInput = EditText(activity).apply {
                hint = "Paste ghp_... or github_pat_... token"
                textSize = 14f
            }
            layout.addView(patInput)
            layout.addView(button("Save token") {
                val raw = patInput.text.toString().trim()
                if (raw.isBlank()) return@button
                status.text = "Verifying token..."
                Thread {
                    val res = GitHubAuth.verifyAndSaveToken(activity, raw)
                    activity.runOnUiThread {
                        when (res) {
                            is GitHubSync.AuthPollResult.Authorized -> showCloud()
                            is GitHubSync.AuthPollResult.Failed -> status.text = res.reason
                            else -> Unit
                        }
                    }
                }.apply { isDaemon = true }.start()
            })
            layout.addView(button("Back") { showHome() })
            replace(layout)
            return
        }

        layout.addView(body("Signed in as @${account.username} (${account.repoFullName ?: GitHubAuth.REPO_NAME})"))
        val autoBox = checkBox("Auto-sync in background", account.autoSync).apply {
            setOnCheckedChangeListener { _, checked -> GitHubSync.setAutoSync(activity, checked) }
        }
        val autoPluginsBox = checkBox("Auto-sync plugins and repos", account.autoSyncPlugins).apply {
            setOnCheckedChangeListener { _, checked -> GitHubSync.setAutoSyncPlugins(activity, checked) }
        }
        val pluginsBox = checkBox("Plugins and repositories", true)
        val settingsBox = checkBox("Plugin settings", true)
        val historyBox = checkBox("Watch history", true)
        val bookmarksBox = checkBox("Bookmarks", true)
        layout.addView(autoBox)
        layout.addView(autoPluginsBox)
        layout.addView(pluginsBox)
        layout.addView(settingsBox)
        layout.addView(historyBox)
        layout.addView(bookmarksBox)

        val statusView = body("Checking cloud snapshot...")
        layout.addView(statusView)

        fun loadClassicPreview() {
            statusView.text = "Checking cloud snapshot..."
            Thread {
                val res = GitHubSync.fetchPreview(activity)
                activity.runOnUiThread {
                    val preview = res.getOrNull()
                    statusView.text = when {
                        res.isFailure -> res.exceptionOrNull()?.message ?: "Could not reach GitHub."
                        preview == null -> "No cloud data found yet for this profile."
                        else -> preview.verdict("Cloud").let { v -> "${v.title} — ${v.remoteSummary}" }
                    }
                }
            }.apply { isDaemon = true }.start()
        }
        loadClassicPreview()

        fun runClassicSync(direction: GitHubSync.SyncDirection) {
            val scope = SyncScope(
                plugins = pluginsBox.isChecked,
                history = historyBox.isChecked,
                bookmarks = bookmarksBox.isChecked,
                pluginSettings = settingsBox.isChecked,
            )
            if (!scope.any) {
                statusView.text = "Pick at least one thing to sync."
                return
            }
            statusView.text = when (direction) {
                GitHubSync.SyncDirection.PULL_ONLY -> "Pulling from GitHub..."
                GitHubSync.SyncDirection.PUSH_ONLY -> "Pushing to GitHub..."
                GitHubSync.SyncDirection.BOTH -> "Syncing with GitHub..."
            }
            Thread {
                val res = GitHubSync.syncNow(
                    context = activity,
                    activity = activity,
                    scope = scope,
                    isBackground = false,
                    direction = direction,
                ) { msg, _ ->
                    activity.runOnUiThread { statusView.text = msg }
                }
                activity.runOnUiThread { statusView.text = res.summary() }
            }.apply { isDaemon = true }.start()
        }

        layout.addView(button("Refresh cloud status") { loadClassicPreview() })
        layout.addView(button("Sync Now") { runClassicSync(GitHubSync.SyncDirection.BOTH) })
        layout.addView(button("Download from Cloud") { runClassicSync(GitHubSync.SyncDirection.PULL_ONLY) })
        layout.addView(button("Upload to Cloud") { runClassicSync(GitHubSync.SyncDirection.PUSH_ONLY) })

        layout.addView(button("Sign out") {
            GitHubAuth.signOut(activity)
            showCloud()
        })
        layout.addView(button("Back") { showHome() })
        replace(layout)
    }

    // ---------------------------------------------------------------- polling

    private fun startPeerPolling(status: TextView) {
        val gen = generation
        val runnable = object : Runnable {
            override fun run() {
                if (gen != generation) return

                val peer = SyncSession.peerName
                if (peer != null) {
                    showConnected(peer, SyncSession.peerAddress ?: "", isHost = true)
                    return
                }

                if (SyncSession.codeExpired) {
                    status.text = "The code expired. Tap New code."
                    return
                }

                handler.postDelayed(this, 500)
            }
        }

        poller = runnable
        handler.postDelayed(runnable, 500)
    }

    private fun startSyncPolling(status: TextView) {
        val gen = generation
        val runnable = object : Runnable {
            override fun run() {
                if (gen != generation) return

                if (SyncSession.syncing) {
                    status.text = SyncSession.syncStatus.ifBlank { "Syncing..." }
                } else {
                    SyncSession.lastResult?.let { status.text = it.summary() }
                }

                handler.postDelayed(this, 500)
            }
        }

        poller = runnable
        handler.postDelayed(runnable, 400)
    }

    private fun loadPeerInventory(target: TextView) {
        val gen = generation
        Thread {
            val inventory = SyncSession.fetchPeerInventory()
            activity.runOnUiThread {
                if (gen != generation) return@runOnUiThread
                target.text = when {
                    inventory == null -> "Could not read the other device's summary. You can still sync."
                    inventory.isNew -> "Other device: new, nothing to overwrite."
                    else -> "Other device: ${inventory.describe()}."
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun stopPolling() {
        poller?.let { handler.removeCallbacks(it) }
        poller = null
    }

    // ------------------------------------------------------------------ views

    private fun container(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
    }

    private fun title(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 20f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 0, 0, 12)
    }

    private fun body(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        setPadding(0, 0, 0, 12)
    }

    private fun codeView(code: String): TextView = TextView(activity).apply {
        text = code
        textSize = 44f
        gravity = Gravity.CENTER
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(0, 24, 0, 24)
    }

    private fun checkBox(text: String, checked: Boolean): CheckBox = CheckBox(activity).apply {
        this.text = text
        isChecked = checked
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(activity).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun replace(view: View) {
        generation++
        stopPolling()
        swappingDialog = true
        dialog?.dismiss()
        swappingDialog = false

        dialog = AlertDialog.Builder(activity)
            .setView(ScrollView(activity).apply { addView(view) })
            .setNegativeButton("Close") { instance, _ -> instance.dismiss() }
            .create()
        dialog?.setOnDismissListener {
            if (!swappingDialog && DeviceSyncPlugin.currentActivity === activity) {
                DeviceSyncPlugin.currentActivity = null
            }
        }
        DeviceSyncPlugin.currentActivity = activity
        dialog?.show()
    }
}
