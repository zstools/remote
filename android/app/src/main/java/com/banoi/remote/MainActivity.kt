// z:\ba-noi\android\app\src\main\java\com\banoi\remote\MainActivity.kt
package com.banoi.remote

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvPin: TextView
    private lateinit var btnMainAction: Button
    private lateinit var btnAccessibility: Button
    private lateinit var btnSettings: Button

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
            updateUiState(true, "Đang kết nối với cháu...")
        } else {
            Toast.makeText(this, "Bà hãy bấm 'Bắt đầu ngay' để cháu hỗ trợ nhé!", Toast.LENGTH_LONG).show()
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        requestScreenCapture()
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ScreenCaptureService.ACTION_STATUS_BROADCAST) {
                val running = intent.getBooleanExtra(ScreenCaptureService.EXTRA_RUNNING, false)
                val text = intent.getStringExtra(ScreenCaptureService.EXTRA_STATUS_TEXT) ?: ""
                updateUiState(running, text)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvPin = findViewById(R.id.tvPin)
        btnMainAction = findViewById(R.id.btnMainAction)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnSettings = findViewById(R.id.btnSettings)

        val pin = Config.getOrCreatePin(this)
        tvPin.text = "${pin.substring(0, 3)} ${pin.substring(3)}"

        btnMainAction.setOnClickListener {
            if (ScreenCaptureService.isRunning) {
                val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_STOP
                }
                startService(stopIntent)
                updateUiState(false, "Đã dừng hỗ trợ")
            } else {
                ensurePermissionsAndStart()
            }
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Tìm 'Hỗ Trợ Bà Nội' trong danh sách và gạt BẬT lên",
                Toast.LENGTH_LONG
            ).show()
        }

        btnSettings.setOnClickListener {
            showServerConfigDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(ScreenCaptureService.ACTION_STATUS_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        refreshAccessibilityButton()
        updateUiState(ScreenCaptureService.isRunning, ScreenCaptureService.lastStatusText)
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
        }
    }

    private fun refreshAccessibilityButton() {
        if (RemoteControlService.isEnabled()) {
            btnAccessibility.text = "✓ Quyền Điều khiển: ĐÃ BẬT"
            btnAccessibility.setTextColor(Color.parseColor("#15803D"))
        } else {
            btnAccessibility.text = "⚠ Bật quyền Điều khiển (Cháu cài 1 lần)"
            btnAccessibility.setTextColor(Color.parseColor("#B45309"))
        }
    }

    private fun updateUiState(running: Boolean, statusText: String) {
        tvStatus.text = statusText
        if (running) {
            btnMainAction.text = "DỪNG KẾT NỐI"
            btnMainAction.setBackgroundColor(Color.parseColor("#DC2626"))
        } else {
            btnMainAction.text = "NHỜ CHÁU HỖ TRỢ"
            btnMainAction.setBackgroundColor(Color.parseColor("#16A34A"))
        }
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun showServerConfigDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val urlInput = EditText(this).apply {
            hint = "wss://banoi-signaling.onrender.com"
            setText(Config.getServerUrl(this@MainActivity))
        }
        val tokenInput = EditText(this).apply {
            hint = "Mật khẩu phòng (để trống nếu không dùng)"
            setText(Config.getToken(this@MainActivity))
        }

        container.addView(TextView(this).apply { text = "Địa chỉ Signaling Server:" })
        container.addView(urlInput)
        container.addView(TextView(this).apply {
            text = "\nMật khẩu phòng (tùy chọn):"
        })
        container.addView(tokenInput)

        AlertDialog.Builder(this)
            .setTitle("Cài đặt Server (Cháu nhập 1 lần)")
            .setView(container)
            .setPositiveButton("Lưu") { _, _ ->
                val url = urlInput.text.toString().trim()
                if (url.startsWith("ws://") || url.startsWith("wss://")) {
                    Config.setServerUrl(this, url)
                    Config.setToken(this, tokenInput.text.toString().trim())
                    Toast.makeText(this, "Đã lưu cấu hình Server!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "URL phải bắt đầu bằng ws:// hoặc wss://", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }
}
