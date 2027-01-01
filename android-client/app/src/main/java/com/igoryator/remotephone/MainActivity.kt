package com.igoryator.remotephone

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.igoryator.remotephone.stream.AbrController
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "remote_phone_prefs"
        private const val KEY_TAB = "tab_index"
        private const val KEY_PAIRING_URI = "pairing_uri"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_MODE = "mode"
        private const val KEY_SHOW_HUD = "show_hud"
    }

    private data class ParsedPairing(val host: String, val port: Int, val token: String)

    private lateinit var tabLayout: TabLayout
    private lateinit var sectionCloud: LinearLayout
    private lateinit var sectionLan: LinearLayout
    private lateinit var editPairingUri: TextInputEditText
    private lateinit var tvCloudParsed: TextView
    private lateinit var editHost: TextInputEditText
    private lateinit var editPort: TextInputEditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var switchHud: MaterialSwitch

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim()
        if (!contents.isNullOrEmpty()) {
            editPairingUri.setText(contents)
            if (parsePairingUri(contents) != null) {
                Toast.makeText(this, "Paired! Connecting...", Toast.LENGTH_SHORT).show()
                connectFromCurrentTab()
            } else {
                Toast.makeText(this, "Invalid QR code (expected rp:// link)", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        tabLayout = findViewById(R.id.tabConnectionMode)
        sectionCloud = findViewById(R.id.sectionCloud)
        sectionLan = findViewById(R.id.sectionLan)
        editPairingUri = findViewById(R.id.editPairingUri)
        tvCloudParsed = findViewById(R.id.tvCloudParsed)
        editHost = findViewById(R.id.editHost)
        editPort = findViewById(R.id.editPort)
        chipGroup = findViewById(R.id.chipGroupQuality)
        switchHud = findViewById(R.id.switchHud)

        val btnScanQr = findViewById<MaterialButton>(R.id.btnScanQr)
        val btnPastePairing = findViewById<MaterialButton>(R.id.btnPastePairing)
        val btnConnect = findViewById<MaterialButton>(R.id.btnConnect)

        editPairingUri.setText(prefs.getString(KEY_PAIRING_URI, ""))
        editHost.setText(prefs.getString(KEY_HOST, "192.168.101.136"))
        editPort.setText(prefs.getInt(KEY_PORT, 9000).toString())
        switchHud.isChecked = prefs.getBoolean(KEY_SHOW_HUD, true)

        val savedMode = prefs.getString(KEY_MODE, AbrController.QualityMode.AUTO_SMOOTH.name)
        val chipId = when (savedMode) {
            AbrController.QualityMode.AUTO_FHD.name -> R.id.chipAutoFhd
            AbrController.QualityMode.TIER_1080P.name -> R.id.chip1080
            AbrController.QualityMode.TIER_720P.name -> R.id.chip720
            AbrController.QualityMode.TIER_540P.name -> R.id.chip540
            AbrController.QualityMode.TIER_360P.name -> R.id.chip360
            else -> R.id.chipAutoSmooth
        }
        chipGroup.check(chipId)

        val savedTab = prefs.getInt(KEY_TAB, 0).coerceIn(0, 1)
        tabLayout.getTabAt(savedTab)?.select()
        applyTabVisibility(savedTab)

        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                applyTabVisibility(tab.position)
                prefs.edit().putInt(KEY_TAB, tab.position).apply()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        editPairingUri.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateParsedStatus(s?.toString().orEmpty())
            }
        })
        updateParsedStatus(editPairingUri.text?.toString().orEmpty())

        btnScanQr.setOnClickListener {
            val opts = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan pairing QR code from Remote Phone dashboard")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            qrLauncher.launch(opts)
        }

        btnPastePairing.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (clip.isEmpty()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            } else {
                editPairingUri.setText(clip)
            }
        }

        btnConnect.setOnClickListener { connectFromCurrentTab() }

        handleDeepLinkIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme.equals("rp", ignoreCase = true)) {
            val uriStr = data.toString()
            if (parsePairingUri(uriStr) != null) {
                tabLayout.getTabAt(0)?.select()
                applyTabVisibility(0)
                editPairingUri.setText(uriStr)
                Toast.makeText(this, "Paired via link — connecting...", Toast.LENGTH_SHORT).show()
                connectFromCurrentTab()
            }
        }
    }

    private fun applyTabVisibility(position: Int) {
        sectionCloud.visibility = if (position == 0) View.VISIBLE else View.GONE
        sectionLan.visibility = if (position == 1) View.VISIBLE else View.GONE
    }

    private fun parsePairingUri(raw: String): ParsedPairing? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("rp", ignoreCase = true)) return null
        val host = uri.host?.trim().orEmpty()
        val port = if (uri.port in 1..65535) uri.port else 9443
        val token = uri.path?.trimStart('/')?.trim().orEmpty()
        if (host.isEmpty() || token.length < 8) return null
        return ParsedPairing(host, port, token)
    }

    private fun updateParsedStatus(raw: String) {
        val parsed = parsePairingUri(raw)
        tvCloudParsed.text = if (parsed != null) {
            "TLS 1.3 Gateway: ${parsed.host}:${parsed.port}  •  Token ready"
        } else if (raw.isBlank()) {
            "Scan the QR code from your cloud dashboard or tap Open in App."
        } else {
            "Expected format: rp://your-domain:9443/rp_..."
        }
    }

    private fun selectedQualityMode(): AbrController.QualityMode = when (chipGroup.checkedChipId) {
        R.id.chipAutoFhd -> AbrController.QualityMode.AUTO_FHD
        R.id.chip1080 -> AbrController.QualityMode.TIER_1080P
        R.id.chip720 -> AbrController.QualityMode.TIER_720P
        R.id.chip540 -> AbrController.QualityMode.TIER_540P
        R.id.chip360 -> AbrController.QualityMode.TIER_360P
        else -> AbrController.QualityMode.AUTO_SMOOTH
    }

    private fun connectFromCurrentTab() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = selectedQualityMode()
        val showHud = switchHud.isChecked

        if (tabLayout.selectedTabPosition == 0) {
            val rawUri = editPairingUri.text?.toString()?.trim().orEmpty()
            val parsed = parsePairingUri(rawUri)
            if (parsed == null) {
                Toast.makeText(this, "Scan a QR code or paste a valid rp:// pairing link", Toast.LENGTH_SHORT).show()
                return
            }
            prefs.edit()
                .putInt(KEY_TAB, 0)
                .putString(KEY_PAIRING_URI, rawUri)
                .putString(KEY_MODE, mode.name)
                .putBoolean(KEY_SHOW_HUD, showHud)
                .apply()

            startActivity(Intent(this, StreamActivity::class.java).apply {
                putExtra(StreamActivity.EXTRA_HOST, parsed.host)
                putExtra(StreamActivity.EXTRA_PORT, parsed.port)
                putExtra(StreamActivity.EXTRA_USE_TLS, true)
                putExtra(StreamActivity.EXTRA_AUTH_TOKEN, parsed.token)
                putExtra(StreamActivity.EXTRA_MODE, mode.name)
                putExtra(StreamActivity.EXTRA_SHOW_HUD, showHud)
            })
        } else {
            val host = editHost.text?.toString()?.trim().orEmpty()
            val port = editPort.text?.toString()?.trim()?.toIntOrNull()
            if (host.isEmpty() || port == null || port !in 1..65535) {
                Toast.makeText(this, "Enter a valid host and port", Toast.LENGTH_SHORT).show()
                return
            }
            prefs.edit()
                .putInt(KEY_TAB, 1)
                .putString(KEY_HOST, host)
                .putInt(KEY_PORT, port)
                .putString(KEY_MODE, mode.name)
                .putBoolean(KEY_SHOW_HUD, showHud)
                .apply()

            startActivity(Intent(this, StreamActivity::class.java).apply {
                putExtra(StreamActivity.EXTRA_HOST, host)
                putExtra(StreamActivity.EXTRA_PORT, port)
                putExtra(StreamActivity.EXTRA_USE_TLS, false)
                putExtra(StreamActivity.EXTRA_MODE, mode.name)
                putExtra(StreamActivity.EXTRA_SHOW_HUD, showHud)
            })
        }
    }
}
