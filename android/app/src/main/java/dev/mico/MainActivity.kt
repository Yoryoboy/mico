package dev.mico

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Minimal UI: asks for permissions and toggles [MicService].
 * Launched with `--ez autostart true` (as the desktop bridge does) it starts the
 * service and moves itself to the background.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var infoView: TextView
    private lateinit var toggle: Button
    private lateinit var batteryButton: Button
    private var autostart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autostart = intent?.getBooleanExtra("autostart", false) == true
        Controls.load(this)

        val pad = (24 * resources.displayMetrics.density).toInt()
        statusView = TextView(this).apply { textSize = 18f; gravity = Gravity.CENTER }
        toggle = Button(this).apply { setOnClickListener { onToggle() } }
        batteryButton = Button(this).apply {
            text = "Permitir uso en segundo plano (batería)"
            setOnClickListener { requestBatteryExemption() }
        }
        infoView = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(0, pad, 0, 0)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply { text = "Mico"; textSize = 32f; gravity = Gravity.CENTER })
            addView(statusView)
            addView(toggle)
            addView(batteryButton)
            addView(infoView)
        })

        if (hasMicPermission()) {
            if (autostart) startAndHide()
        } else {
            requestPerms()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("autostart", false) && hasMicPermission()) startAndHide()
    }

    override fun onResume() {
        super.onResume()
        MicService.onStatus = { s -> runOnUiThread { render(s) } }
        Controls.onChange = { runOnUiThread { render(MicService.status) } }
        render(MicService.status)
    }

    override fun onPause() {
        MicService.onStatus = null
        Controls.onChange = null
        super.onPause()
    }

    private fun batteryExempt() =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        )
    }

    private fun render(s: String) {
        statusView.text = s
        batteryButton.visibility = if (batteryExempt()) View.GONE else View.VISIBLE
        val addrs = Net.addresses().joinToString("\n") { (kind, ip) -> "$kind: $ip" }
        infoView.text = "${Controls.summary()}\n\nToken: ${Token.get(this)}\nPuerto: ${MicService.PORT}\n$addrs"
        toggle.text = if (MicService.running) "Detener" else "Iniciar"
    }

    private fun onToggle() {
        if (MicService.running) {
            MicService.stop(this)
            render("Detenido")
        } else if (hasMicPermission()) {
            MicService.start(this)
        } else {
            requestPerms()
        }
    }

    private fun startAndHide() {
        MicService.start(this)
        moveTaskToBack(true)
    }

    private fun hasMicPermission() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(perms.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasMicPermission()) {
            MicService.start(this)
            if (autostart) moveTaskToBack(true)
        } else {
            render("Mico necesita permiso de micrófono")
        }
    }
}
