package com.simplecam

import android.os.Bundle
import android.view.Surface
import android.view.WindowManager
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import com.simplecam.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.backButton.setOnClickListener { finish() }

        val preferences = getSharedPreferences(CameraPreferences.NAME, MODE_PRIVATE)
        binding.autoRotateSwitch.isChecked = preferences.getBoolean(CameraPreferences.AUTO_ROTATE, true)
        binding.autoRotateSwitch.setOnCheckedChangeListener { _, enabled ->
            preferences.edit()
                .putBoolean(CameraPreferences.AUTO_ROTATE, enabled)
                .apply {
                    if (!enabled) {
                        putInt(
                            CameraPreferences.LOCKED_ROTATION,
                            binding.root.display?.rotation ?: Surface.ROTATION_0,
                        )
                    }
                }
                .apply()
        }
        binding.swapVolumeKeysSwitch.isChecked = preferences.getBoolean(
            CameraPreferences.SWAP_VOLUME_KEYS,
            false,
        )
        binding.swapVolumeKeysSwitch.setOnCheckedChangeListener { _, enabled ->
            preferences.edit()
                .putBoolean(CameraPreferences.SWAP_VOLUME_KEYS, enabled)
                .apply()
        }
        binding.keepScreenOnSwitch.isChecked = preferences.getBoolean(
            CameraPreferences.KEEP_SCREEN_ON,
            true,
        )
        applyKeepScreenOn(binding.keepScreenOnSwitch.isChecked)
        binding.keepScreenOnSwitch.setOnCheckedChangeListener { _, enabled ->
            preferences.edit()
                .putBoolean(CameraPreferences.KEEP_SCREEN_ON, enabled)
                .apply()
            applyKeepScreenOn(enabled)
        }

        val sleepTimeouts = listOf(
            SleepTimeout(30_000L, "30 秒"),
            SleepTimeout(60_000L, "1 分钟"),
            SleepTimeout(DEFAULT_CAMERA_IDLE_TIMEOUT_MS, "2 分钟"),
            SleepTimeout(5 * 60_000L, "5 分钟"),
            SleepTimeout(0L, "永不休眠"),
        )
        fun updateSleepTimeoutLabel(timeoutMs: Long) {
            binding.sleepTimeoutButton.text = sleepTimeouts
                .firstOrNull { it.timeoutMs == timeoutMs }
                ?.label
                ?: "2 分钟"
        }
        updateSleepTimeoutLabel(
            preferences.getLong(
                CameraPreferences.CAMERA_IDLE_TIMEOUT_MS,
                DEFAULT_CAMERA_IDLE_TIMEOUT_MS,
            ),
        )
        binding.sleepTimeoutButton.setOnClickListener { button ->
            PopupMenu(this, button).apply {
                sleepTimeouts.forEachIndexed { index, timeout ->
                    menu.add(0, index, index, timeout.label)
                }
                setOnMenuItemClickListener { item ->
                    val timeout = sleepTimeouts[item.itemId]
                    preferences.edit()
                        .putLong(CameraPreferences.CAMERA_IDLE_TIMEOUT_MS, timeout.timeoutMs)
                        .apply()
                    updateSleepTimeoutLabel(timeout.timeoutMs)
                    true
                }
                show()
            }
        }
    }

    private fun applyKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private data class SleepTimeout(
        val timeoutMs: Long,
        val label: String,
    )

    private companion object {
        const val DEFAULT_CAMERA_IDLE_TIMEOUT_MS = 2 * 60 * 1_000L
    }
}
