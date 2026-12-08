package com.example.graphos

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.graphos.databinding.ActivityServersBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** First screen: pick the computer to draw on. */
class ServersActivity : AppCompatActivity() {
    private lateinit var b: ActivityServersBinding
    private lateinit var prefs: Prefs
    private var dialog: AlertDialog? = null
    private var startedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityServersBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        b.manualButton.setOnClickListener { askForAddress() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { Discovery.computers.collect { render(it) } }
                launch { Link.state.collect { onLinkState(it) } }
                launch {
                    // after a few seconds without results, explain what to check
                    while (true) {
                        delay(1000)
                        val waited = SystemClock.elapsedRealtime() - startedAt > 4000
                        b.emptyHint.visibility =
                            if (waited && Discovery.computers.value.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        startedAt = SystemClock.elapsedRealtime()
        Discovery.start(this)
    }

    override fun onStop() {
        super.onStop()
        Discovery.stop()
    }

    private fun render(computers: List<Computer>) {
        b.list.removeAllViews()
        for (c in computers) {
            val item = LayoutInflater.from(this).inflate(R.layout.item_computer, b.list, false)
            item.findViewById<TextView>(R.id.name).text = c.name
            val state = getString(if (prefs.token(c.id) != null) R.string.paired else R.string.new_computer)
            item.findViewById<TextView>(R.id.detail).text = if (c.usb) getString(R.string.via_usb, state) else state
            item.setOnClickListener { connect(c) }
            b.list.addView(item)
        }
    }

    private fun connect(c: Computer) {
        Link.connect(this, c)
        dialog?.dismiss()
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(c.name)
            .setMessage(R.string.connecting)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> Link.disconnect() }
            .show()
    }

    private fun onLinkState(s: Link.State) {
        when (s) {
            is Link.State.Connecting -> dialog?.setMessage(getString(R.string.connecting))
            is Link.State.Waiting -> dialog?.setMessage(getString(R.string.approve_on_computer, s.name))
            is Link.State.Connected, is Link.State.Reconnecting -> {
                dialog?.dismiss()
                dialog = null
                if (s is Link.State.Connected) {
                    startActivity(Intent(this, SessionActivity::class.java))
                }
            }
            is Link.State.Failed -> {
                dialog?.dismiss()
                dialog = MaterialAlertDialogBuilder(this)
                    .setMessage(s.message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                Link.acknowledge()
            }
            Link.State.Idle -> Unit
        }
    }

    private fun askForAddress() {
        val input = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        val layout = TextInputLayout(this).apply {
            hint = getString(R.string.address_hint)
            addView(input)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val frame = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(layout)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.manual_connect)
            .setView(frame)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.connect) { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    val host = text.substringBefore(':')
                    val port = text.substringAfter(':', "5557").toIntOrNull() ?: 5557
                    connect(Computer(id = "manual-$host", name = host, host = host, port = port))
                }
            }
            .show()
    }
}
