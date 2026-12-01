package com.devicesync

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Classic-view version of the sync screen. It is used when Compose cannot be
 * loaded at runtime, so it deliberately has no Compose imports. The feature
 * set matches the Compose screen minus the device picker.
 */
class ClassicSyncScreen(private val activity: Activity) {

    private val handler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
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
        layout.addView(body("Enter the 4-digit code shown on the other device."))

        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(4))
            hint = "0000"
            gravity = Gravity.CENTER
            textSize = 28f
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
            if (!code.matches(Regex("\\d{4}"))) {
                status.text = "Enter exactly 4 digits."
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
        val historyBox = checkBox("Watch history", true)
        val bookmarksBox = checkBox("Bookmarks", true)
        layout.addView(pluginsBox)
        layout.addView(historyBox)
        layout.addView(bookmarksBox)

        layout.addView(button("Start sync") {
            val scope = SyncScope(
                plugins = pluginsBox.isChecked,
                history = historyBox.isChecked,
                bookmarks = bookmarksBox.isChecked,
            )
            if (!scope.any) {
                statusView.text = "Pick at least one thing to sync."
                return@button
            }

            pluginsBox.isEnabled = false
            historyBox.isEnabled = false
            bookmarksBox.isEnabled = false
            statusView.text = "Starting..."

            SyncSession.startGuestSync(activity, scope) { result ->
                statusView.text = result.summary()
                pluginsBox.isEnabled = true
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
        dialog?.dismiss()

        dialog = AlertDialog.Builder(activity)
            .setView(ScrollView(activity).apply { addView(view) })
            .setNegativeButton("Close") { instance, _ -> instance.dismiss() }
            .create()
        dialog?.show()
        DeviceSyncPlugin.currentActivity = activity
    }
}
