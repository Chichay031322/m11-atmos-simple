package com.fiio.m11atmossimple

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

class MainActivity : AppCompatActivity() {

    private lateinit var switchDolbyAtmos: SwitchCompat
    private lateinit var seekSurroundWidth: SeekBar
    private lateinit var tvSurroundWidth: TextView
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvSessionId: TextView
    private lateinit var tvVirtualizerSupported: TextView
    private lateinit var tvLastError: TextView

    private var suppressUiEvents = false

    private val diagnosticsListener: () -> Unit = {
        runOnUiThread { refreshDiagnostics() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        switchDolbyAtmos = findViewById(R.id.switchDolbyAtmos)
        seekSurroundWidth = findViewById(R.id.seekSurroundWidth)
        tvSurroundWidth = findViewById(R.id.tvSurroundWidth)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvSessionId = findViewById(R.id.tvSessionId)
        tvVirtualizerSupported = findViewById(R.id.tvVirtualizerSupported)
        tvLastError = findViewById(R.id.tvLastError)

        suppressUiEvents = true
        switchDolbyAtmos.isChecked = AtmosDiagnostics.surroundEnabled
        seekSurroundWidth.progress = AtmosDiagnostics.surroundWidthPercent
        tvSurroundWidth.text = "Surround Width: ${AtmosDiagnostics.surroundWidthPercent}%"
        suppressUiEvents = false

        switchDolbyAtmos.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            AtmosDiagnostics.surroundEnabled = isChecked
            if (isChecked) {
                dispatchService(AtmosService.ACTION_START, true, seekSurroundWidth.progress)
            } else {
                dispatchService(AtmosService.ACTION_STOP, false, seekSurroundWidth.progress)
            }
            refreshDiagnostics()
        }

        seekSurroundWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvSurroundWidth.text = "Surround Width: $progress%"
                if (fromUser && !suppressUiEvents) {
                    AtmosDiagnostics.surroundWidthPercent = progress
                    if (switchDolbyAtmos.isChecked) {
                        dispatchService(AtmosService.ACTION_UPDATE, true, progress)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Start foreground service automatically if switch is ON
        if (switchDolbyAtmos.isChecked) {
            dispatchService(AtmosService.ACTION_START, true, seekSurroundWidth.progress)
        }
        refreshDiagnostics()
    }

    override fun onStart() {
        super.onStart()
        AtmosDiagnostics.addListener(diagnosticsListener)
        refreshDiagnostics()
    }

    override fun onStop() {
        AtmosDiagnostics.removeListener(diagnosticsListener)
        super.onStop()
    }

    private fun dispatchService(action: String, enabled: Boolean, widthPercent: Int) {
        val intent = Intent(this, AtmosService::class.java).apply {
            this.action = action
            putExtra(AtmosService.EXTRA_ENABLED, enabled)
            putExtra(AtmosService.EXTRA_WIDTH, widthPercent)
        }

        try {
            if (action == AtmosService.ACTION_STOP && !AtmosDiagnostics.serviceRunning) {
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && action != AtmosService.ACTION_STOP) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            AtmosDiagnostics.lastError = "Service start error: ${e.message}"
            refreshDiagnostics()
        }
    }

    private fun refreshDiagnostics() {
        tvServiceStatus.text = if (AtmosDiagnostics.serviceRunning) {
            "Service Status: Running"
        } else {
            "Service Status: Stopped"
        }

        val sessionText = when {
            AtmosDiagnostics.lastBoundPlayerSession != null && AtmosDiagnostics.activeSessions.isNotEmpty() -> {
                "Session ${AtmosDiagnostics.lastBoundPlayerSession} (Player) · All: ${AtmosDiagnostics.activeSessions.joinToString()}"
            }
            AtmosDiagnostics.activeSessions.contains(0) -> {
                "Session 0 (Global Output Mix)"
            }
            AtmosDiagnostics.activeSessions.isNotEmpty() -> {
                AtmosDiagnostics.activeSessions.joinToString(", ") { "Session $it" }
            }
            else -> "None"
        }
        tvSessionId.text = "Active Audio Session ID: $sessionText"

        val supportedText = when (AtmosDiagnostics.virtualizerSupported) {
            true -> "True"
            false -> "False"
            null -> "Checking..."
        }
        tvVirtualizerSupported.text = "Hardware Virtualizer Supported: $supportedText"
        tvLastError.text = "Last Error Message: ${AtmosDiagnostics.lastError}"
    }
}