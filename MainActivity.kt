package app.voicehelper

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var infoLabel: TextView
    private lateinit var powerButton: Button
    private var active = false

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grantedMap ->
        val audioOk = grantedMap[Manifest.permission.RECORD_AUDIO] == true ||
            isGranted(Manifest.permission.RECORD_AUDIO)
        if (audioOk) launchService() else infoLabel.text = "Microphone access is required."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        allowOverLockScreen()
        buildScreen()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(56, 88, 56, 56)
            setBackgroundColor(0xFF0B0D11.toInt())
        }

        val heading = TextView(this).apply {
            text = "Jarvis"
            textSize = 28f
            setTextColor(0xFFF3F5F8.toInt())
        }

        infoLabel = TextView(this).apply {
            text = "Tap Start to listen hands-free."
            textSize = 14f
            setTextColor(0xFF8D96A5.toInt())
            setPadding(0, 16, 0, 48)
        }

        powerButton = Button(this).apply {
            text = "Start Listening"
            setOnClickListener {
                if (active) haltService() else checkPermissionsThenStart()
            }
        }

        val sendAccessBtn = Button(this).apply {
            text = "WhatsApp Auto-Send Access"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val batteryBtn = Button(this).apply {
            text = "Unrestricted Battery"
            setOnClickListener { openBatteryWhitelist() }
        }

        val overlayBtn = Button(this).apply {
            text = "Display Over Lock Screen"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    !Settings.canDrawOverlays(this@MainActivity)
                ) {
                    val uri = Uri.fromParts("package", packageName, null)
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri))
                }
            }
        }

        listOf(heading, infoLabel, powerButton, sendAccessBtn, batteryBtn, overlayBtn)
            .forEach(root::addView)

        setContentView(root)
    }

    private fun allowOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun checkPermissionsThenStart() {
        val required = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.CALL_PHONE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val missing = required.filterNot(::isGranted)
        if (missing.isEmpty()) launchService() else requestPerms.launch(missing.toTypedArray())
    }

    private fun launchService() {
        val intent = Intent(this, JarvisVoiceService::class.java)
        ContextCompat.startForegroundService(this, intent)
        active = true
        infoLabel.text = "Listening for Hey Jarvis..."
        powerButton.text = "Stop Listening"
    }

    private fun haltService() {
        stopService(Intent(this, JarvisVoiceService::class.java))
        active = false
        infoLabel.text = "Stopped."
        powerButton.text = "Start Listening"
    }

    private fun openBatteryWhitelist() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val uri = Uri.fromParts("package", packageName, null)
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri))
        }
    }

    private fun isGranted(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
}
