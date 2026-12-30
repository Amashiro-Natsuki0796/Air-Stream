package io.airstrem

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import io.airstrem.cast.AirPlayCastService
import io.airstrem.discovery.AirPlayDevice
import io.airstrem.discovery.AirPlayDiscovery

class MainActivity : Activity() {
    private lateinit var discovery: AirPlayDiscovery
    private lateinit var deviceList: LinearLayout
    private lateinit var status: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var captureButton: Button
    private lateinit var modeSpinner: Spinner
    private lateinit var delayLabel: TextView
    private lateinit var volumeLabel: TextView
    private lateinit var batteryOptimizationLabel: TextView
    private var multicastLock: WifiManager.MulticastLock? = null
    private var pendingReceiver: AirPlayDevice? = null
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private val selectedMode: String
        get() = if (modeSpinner.selectedItemPosition == 1) AirPlayCastService.MODE_ROOT else AirPlayCastService.MODE_NATIVE
    private val delayMs: Int get() = prefs.getInt(KEY_DELAY, 1500).coerceIn(0, 5000)
    private val receiverVolume: Int get() = prefs.getInt(KEY_VOLUME, 25).coerceIn(0, 100)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discovery = AirPlayDiscovery(this)
        setContentView(buildContent())
        requestRuntimePermissions()
    }

    override fun onDestroy() {
        discovery.stop()
        multicastLock?.release()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (::batteryOptimizationLabel.isInitialized) updateBatteryOptimizationStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSIONS_REQUEST) startDiscovery()
    }

    @Deprecated("Framework callback retained for minSdk 29 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PROJECTION_REQUEST) return
        val receiver = pendingReceiver
        pendingReceiver = null
        if (resultCode == RESULT_OK && data != null && receiver != null) startNativeCast(receiver, resultCode, data)
        else status.text = "System audio permission was not granted"
    }

    private fun buildContent(): View {
        val padding = dp(20)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(getColor(R.color.surface))
            addView(label("Air Stream", 28f))
            addView(label("AirPlay 2 audio to HomePod", 15f), margins(bottom = dp(14)))
            status = label("Preparing discovery", 14f)
            addView(status, margins(bottom = dp(10)))
            addView(Button(context).apply { text = "Scan receivers"; setOnClickListener { startDiscovery() } }, margins(bottom = dp(6)))
            addView(Button(context).apply {
                text = "Settings"
                setOnClickListener { settingsPanel.visibility = if (settingsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
            }, margins(bottom = dp(8)))
            settingsPanel = buildSettings()
            settingsPanel.visibility = View.GONE
            addView(settingsPanel, margins(bottom = dp(10)))
            deviceList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            addView(deviceList, LinearLayout.LayoutParams(-1, 0, 1f))
            captureButton = Button(context).apply {
                text = "Select a receiver to cast"
                isEnabled = false
                setOnClickListener { stopCasting() }
            }
            addView(captureButton)
        }
    }

    private fun buildSettings(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setBackgroundColor(getColor(R.color.surface_high))
        addView(label("Capture mode", 14f))
        modeSpinner = Spinner(context)
        modeSpinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("System native / MediaProjection", "Root / AirMusic module system mix"))
        modeSpinner.setSelection(if (prefs.getString(KEY_MODE, AirPlayCastService.MODE_NATIVE) == AirPlayCastService.MODE_ROOT) 1 else 0)
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putString(KEY_MODE, if (position == 1) AirPlayCastService.MODE_ROOT else AirPlayCastService.MODE_NATIVE).apply()
                status.text = if (position == 1) "Compatible with the official AirMusic Magisk module" else "Native system capture selected"
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        addView(modeSpinner, margins(bottom = dp(8)))
        addView(label("AirPlay audio delay", 14f))
        delayLabel = label("${delayMs} ms", 14f)
        addView(delayLabel)
        addView(SeekBar(context).apply {
            max = 5000
            progress = delayMs
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    val selected = value
                    prefs.edit().putInt(KEY_DELAY, selected).apply()
                    delayLabel.text = "$selected ms"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        })
        addView(label("Higher delay improves Wi-Fi stability; lower delay reduces latency.", 12f), margins(bottom = dp(10)))
        addView(label("Streaming-device volume", 14f))
        volumeLabel = label("${receiverVolume}%", 14f)
        addView(volumeLabel)
        addView(SeekBar(context).apply {
            max = 100
            progress = receiverVolume
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    val selected = value.coerceIn(0, 100)
                    prefs.edit().putInt(KEY_VOLUME, selected).apply()
                    volumeLabel.text = "$selected%"
                    if (fromUser && captureButton.isEnabled) {
                        startService(AirPlayCastService.volumeIntent(this@MainActivity, selected))
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        })
        addView(label("Controls the HomePod/AirPlay receiver volume; it does not change phone media volume.", 12f), margins(bottom = dp(10)))
        addView(label("Battery optimization", 14f))
        batteryOptimizationLabel = label("Checking current status...", 12f)
        addView(batteryOptimizationLabel, margins(bottom = dp(4)))
        addView(Button(context).apply {
            text = "Open ignored-apps list"
            isAllCaps = false
            setOnClickListener { openBatteryOptimizationSettings() }
        })
        addView(label("Allow Air Stream to run unrestricted so Android does not interrupt a long casting session.", 12f))
        updateBatteryOptimizationStatus()
    }

    private fun updateBatteryOptimizationStatus() {
        val ignored = runCatching {
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)
        batteryOptimizationLabel.text = if (ignored) {
            "Status: ignored by battery optimization (recommended)"
        } else {
            "Status: battery optimization is still enabled for Air Stream"
        }
    }

    private fun openBatteryOptimizationSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        val target = candidates.firstOrNull { it.resolveActivity(packageManager) != null }
        if (target != null) {
            startActivity(target)
            status.text = "Find Air Stream and allow unrestricted battery use"
        } else {
            status.text = "This device does not expose battery optimization settings"
        }
    }

    private fun startDiscovery() {
        if (multicastLock == null) multicastLock = getSystemService(WifiManager::class.java)
            .createMulticastLock("AirStremDiscovery").apply { setReferenceCounted(false) }
        multicastLock?.let { if (!it.isHeld) it.acquire() }
        discovery.start(::renderDevices) { message -> runOnUiThread { status.text = message } }
    }

    private fun renderDevices(devices: List<AirPlayDevice>) = runOnUiThread {
        deviceList.removeAllViews()
        if (devices.isEmpty()) {
            deviceList.addView(label("No AirPlay receivers found on this Wi-Fi network.", 14f))
            return@runOnUiThread
        }
        devices.forEach { device ->
            deviceList.addView(Button(this).apply {
                text = "${device.name}  |  ${if (device.isAirPlay2Candidate) "AirPlay" else "RAOP"}"
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnClickListener { connect(device) }
            }, margins(bottom = dp(6)))
        }
    }

    private fun connect(device: AirPlayDevice) {
        pendingReceiver = device
        if (selectedMode == AirPlayCastService.MODE_ROOT) {
            // Root mode deliberately has no microphone permission flow.
            startRootCast(device)
        } else {
            status.text = "Grant system audio capture to cast to ${device.name}"
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), PROJECTION_REQUEST)
        }
    }

    private fun startRootCast(receiver: AirPlayDevice) {
        status.text = "Requesting root and preparing the system-mix service..."
        startForegroundService(AirPlayCastService.startIntent(this, 0, null, receiver, selectedMode, delayMs, receiverVolume))
        pendingReceiver = null
        captureButton.isEnabled = true
        captureButton.text = "Stop casting"
    }

    private fun startNativeCast(receiver: AirPlayDevice, resultCode: Int, data: Intent) {
        startForegroundService(AirPlayCastService.startIntent(this, resultCode, data, receiver, selectedMode, delayMs, receiverVolume))
        captureButton.isEnabled = true
        captureButton.text = "Stop casting"
        status.text = "Connecting to ${receiver.name}"
    }

    private fun stopCasting() {
        if (!captureButton.isEnabled) return
        startService(AirPlayCastService.stopIntent(this))
        captureButton.isEnabled = false
        captureButton.text = "Select a receiver to cast"
        status.text = "Capture stopped; phone audio restored"
    }

    private fun requestRuntimePermissions() {
        val required = buildList {
            if (Build.VERSION.SDK_INT >= 33) { add(Manifest.permission.NEARBY_WIFI_DEVICES); add(Manifest.permission.POST_NOTIFICATIONS) }
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (required.isEmpty()) startDiscovery() else requestPermissions(required.toTypedArray(), PERMISSIONS_REQUEST)
    }

    private fun label(text: String, size: Float) = TextView(this).apply { this.text = text; textSize = size; setTextColor(getColor(R.color.ink)) }
    private fun margins(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, top, 0, bottom) }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PREFS = "airstrem_settings"
        private const val KEY_MODE = "capture_mode"
        private const val KEY_DELAY = "audio_delay_ms"
        private const val KEY_VOLUME = "receiver_volume"
        private const val PERMISSIONS_REQUEST = 10
        private const val PROJECTION_REQUEST = 11
    }
}
