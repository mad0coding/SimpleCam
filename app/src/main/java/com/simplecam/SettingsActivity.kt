package com.simplecam

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.simplecam.databinding.ActivitySettingsBinding

/** Placeholder settings screen; camera options will be added here later. */
class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.backButton.setOnClickListener { finish() }
    }
}
