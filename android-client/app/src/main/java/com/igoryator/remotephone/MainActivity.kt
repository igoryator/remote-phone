package com.igoryator.remotephone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.igoryator.remotephone.stream.AbrController

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "remote_phone_prefs"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_MODE = "mode"
        private const val KEY_SHOW_HUD = "show_hud"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editHost = findViewById<TextInputEditText>(R.id.editHost)
        val editPort = findViewById<TextInputEditText>(R.id.editPort)
        val chipGroup = findViewById<ChipGroup>(R.id.chipGroupQuality)
        val switchHud = findViewById<MaterialSwitch>(R.id.switchHud)
        val btnConnect = findViewById<MaterialButton>(R.id.btnConnect)

        editHost.setText(prefs.getString(KEY_HOST, "192.168.101.136"))
        editPort.setText(prefs.getInt(KEY_PORT, 9000).toString())
        switchHud.isChecked = prefs.getBoolean(KEY_SHOW_HUD, true)

        val savedMode = prefs.getString(KEY_MODE, AbrController.QualityMode.AUTO_SMOOTH.name)
        val chipId = when (savedMode) {
            AbrController.QualityMode.AUTO_BALANCED.name -> R.id.chipAutoBalanced
            AbrController.QualityMode.AUTO_SHARP.name -> R.id.chipAutoSharp
            AbrController.QualityMode.TIER_720P.name -> R.id.chip720
            AbrController.QualityMode.TIER_540P.name -> R.id.chip540
            AbrController.QualityMode.TIER_432P.name -> R.id.chip432
            AbrController.QualityMode.TIER_360P.name -> R.id.chip360
            else -> R.id.chipAutoSmooth
        }
        chipGroup.check(chipId)

        btnConnect.setOnClickListener {
            val host = editHost.text?.toString()?.trim().orEmpty()
            val port = editPort.text?.toString()?.trim()?.toIntOrNull()
            if (host.isEmpty() || port == null || port !in 1..65535) {
                Toast.makeText(this, "Enter a valid host and port", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val mode = when (chipGroup.checkedChipId) {
                R.id.chipAutoBalanced -> AbrController.QualityMode.AUTO_BALANCED
                R.id.chipAutoSharp -> AbrController.QualityMode.AUTO_SHARP
                R.id.chip720 -> AbrController.QualityMode.TIER_720P
                R.id.chip540 -> AbrController.QualityMode.TIER_540P
                R.id.chip432 -> AbrController.QualityMode.TIER_432P
                R.id.chip360 -> AbrController.QualityMode.TIER_360P
                else -> AbrController.QualityMode.AUTO_SMOOTH
            }

            prefs.edit()
                .putString(KEY_HOST, host)
                .putInt(KEY_PORT, port)
                .putString(KEY_MODE, mode.name)
                .putBoolean(KEY_SHOW_HUD, switchHud.isChecked)
                .apply()

            val intent = Intent(this, StreamActivity::class.java).apply {
                putExtra(StreamActivity.EXTRA_HOST, host)
                putExtra(StreamActivity.EXTRA_PORT, port)
                putExtra(StreamActivity.EXTRA_MODE, mode.name)
                putExtra(StreamActivity.EXTRA_SHOW_HUD, switchHud.isChecked)
            }
            startActivity(intent)
        }
    }
}
