package com.simplecam

import android.os.Bundle
import android.view.Surface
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
    }
}
