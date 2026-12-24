package com.tfthelper.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tfthelper.R
import com.tfthelper.capture.RoiConfigManager
import com.tfthelper.capture.ScreenCaptureService
import com.tfthelper.data.MetaRepository
import com.tfthelper.data.models.GamePreset
import com.tfthelper.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var metaRepo: MetaRepository
    private lateinit var roiManager: RoiConfigManager
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "悬浮助手已启动，现在可以切换到云顶之弈了", Toast.LENGTH_LONG).show()
            updateStatusUi()
        } else {
            Toast.makeText(this, "需要允许屏幕录制权限才能实时分析画面", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        updateStatusUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        metaRepo = MetaRepository(this)
        roiManager = RoiConfigManager(this)
        loadSavedSettings()
        bindListeners()
        updateStatusUi()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        updateStatusUi()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun loadSavedSettings() {
        val metaPrefs = getSharedPreferences("tft_meta_prefs", Context.MODE_PRIVATE)
        binding.etMetaUrl.setText(metaPrefs.getString("meta_url", ""))

        val vlmPrefs = getSharedPreferences("tft_vlm_prefs", Context.MODE_PRIVATE)
        binding.etVlmBaseUrl.setText(vlmPrefs.getString("base_url", "https://generativelanguage.googleapis.com/v1beta/openai"))
        binding.etVlmModel.setText(vlmPrefs.getString("model", "gemini-2.5-flash"))
        binding.etVlmApiKey.setText(vlmPrefs.getString("api_key", ""))
    }

    private fun bindListeners() {
        binding.btnPresetTft.setOnClickListener {
            roiManager.setGamePreset(GamePreset.TFT_GLOBAL, resetCustomRects = true)
            Toast.makeText(this, "已切换为：国际服 TFT 手游识别框预设", Toast.LENGTH_SHORT).show()
            updateStatusUi()
        }

        binding.btnPresetJcc.setOnClickListener {
            roiManager.setGamePreset(GamePreset.JCC_CN, resetCustomRects = true)
            Toast.makeText(this, "已切换为：国服金铲铲之战识别框预设", Toast.LENGTH_SHORT).show()
            updateStatusUi()
        }

        binding.btnStartAssistant.setOnClickListener {
            if (ScreenCaptureService.isRunning) {
                stopService(Intent(this, ScreenCaptureService::class.java))
                Toast.makeText(this, "已停止悬浮助手", Toast.LENGTH_SHORT).show()
                updateStatusUi()
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予「显示在其他应用上层」悬浮窗权限", Toast.LENGTH_LONG).show()
                openOverlaySettings()
                return@setOnClickListener
            }
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }

        binding.btnCalibrateRoi.setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java))
        }

        binding.btnOverlayPerm.setOnClickListener {
            openOverlaySettings()
        }

        binding.btnBatteryPerm.setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                runCatching { startActivity(intent) }.onFailure {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            } else {
                Toast.makeText(this, "已处于电池无限制白名单", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSyncMeta.setOnClickListener {
            val url = binding.etMetaUrl.text?.toString().orEmpty().trim()
            getSharedPreferences("tft_meta_prefs", Context.MODE_PRIVATE)
                .edit().putString("meta_url", url).apply()
            if (url.isBlank()) {
                Toast.makeText(this, "当前使用内置 Patch ${metaRepo.currentMeta.patch} 数据包", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnSyncMeta.isEnabled = false
            uiScope.launch {
                val res = metaRepo.syncFromUrl(url)
                binding.btnSyncMeta.isEnabled = true
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
                updateStatusUi()
            }
        }

        binding.btnSaveVlm.setOnClickListener {
            getSharedPreferences("tft_vlm_prefs", Context.MODE_PRIVATE).edit()
                .putString("base_url", binding.etVlmBaseUrl.text?.toString().orEmpty().trim())
                .putString("model", binding.etVlmModel.text?.toString().orEmpty().trim())
                .putString("api_key", binding.etVlmApiKey.text?.toString().orEmpty().trim())
                .apply()
            Toast.makeText(this, "AI 深度棋路配置已保存在本机", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateStatusUi() {
        val overlayOk = Settings.canDrawOverlays(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val activePreset = roiManager.getGamePreset()

        binding.tvPermissionStatus.text = buildString {
            append("当前预设：${activePreset.labelZh}\n")
            append("悬浮窗权限：${if (overlayOk) "已就绪 ✓" else "未授权（点下方授权）"}\n")
            append("后台保活白名单：${if (batteryOk) "已开启 ✓" else "建议开启（防系统清理）"}\n")
            append("助手状态：${if (ScreenCaptureService.isRunning) "运行中 ●" else "未启动"}")
        }

        val activeColor = ContextCompat.getColor(this, R.color.accent_teal)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        binding.btnPresetTft.setTextColor(if (activePreset == GamePreset.TFT_GLOBAL) activeColor else inactiveColor)
        binding.btnPresetJcc.setTextColor(if (activePreset == GamePreset.JCC_CN) activeColor else inactiveColor)
        binding.btnPresetTft.text = if (activePreset == GamePreset.TFT_GLOBAL) "✓ 国际服 TFT 手游" else "国际服 TFT 手游"
        binding.btnPresetJcc.text = if (activePreset == GamePreset.JCC_CN) "✓ 国服金铲铲之战" else "国服金铲铲之战"

        binding.btnStartAssistant.text = if (ScreenCaptureService.isRunning) "停止悬浮助手" else "启动悬浮助手"

        val meta = metaRepo.currentMeta
        binding.tvMetaStatus.text = "当前版本：Patch ${meta.patch}（${meta.setName}）\n" +
            "已加载：${meta.completedItems.size} 件成装 · ${meta.augments.size} 个海克斯 · ${meta.comps.size} 套主流阵容"
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
