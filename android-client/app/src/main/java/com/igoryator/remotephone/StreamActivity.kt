package com.igoryator.remotephone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.igoryator.remotephone.camera.CameraStreamer
import com.igoryator.remotephone.input.TouchMapper
import com.igoryator.remotephone.protocol.Protocol
import com.igoryator.remotephone.stream.AbrController
import com.igoryator.remotephone.stream.RemoteSession
import kotlinx.coroutines.launch
import java.util.Locale

class StreamActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SHOW_HUD = "extra_show_hud"
        const val EXTRA_USE_TLS = "extra_use_tls"
        const val EXTRA_AUTH_TOKEN = "extra_auth_token"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var videoSurface: SurfaceView
    private lateinit var statusOverlay: LinearLayout
    private lateinit var tvConnectionStatus: TextView
    private lateinit var pillStats: LinearLayout
    private lateinit var viewGradeDot: View
    private lateinit var tvPillSummary: TextView
    private lateinit var hudPanel: LinearLayout
    private lateinit var tvHudDetails: TextView
    private lateinit var textInputBar: LinearLayout
    private lateinit var editRemoteText: EditText
    private lateinit var btnNavSpeaker: Button
    private lateinit var btnNavMic: Button

    private lateinit var modeButtons: Map<AbrController.QualityMode, Button>

    private lateinit var session: RemoteSession
    private lateinit var cameraStreamer: CameraStreamer
    private var pendingCameraRequest: Protocol.CameraRequest? = null
    private var currentVideoWidth = 720
    private var currentVideoHeight = 1280
    private var hudExpanded = false
    private var lastTouchMoveMs = 0L

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingCameraRequest
        pendingCameraRequest = null
        if (granted && req != null && req.active) {
            cameraStreamer.startCamera(req.facing, req.width, req.height, req.fps)
        } else if (!granted) {
            Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            session.setMicEnabled(true)
            updateAudioButtons()
            Toast.makeText(this, "Microphone streaming to remote phone", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Microphone permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_stream)
        volumeControlStream = AudioManager.STREAM_MUSIC
        enableImmersiveMode()

        val host = intent.getStringExtra(EXTRA_HOST) ?: "192.168.101.136"
        val port = intent.getIntExtra(EXTRA_PORT, 9000)
        val useTls = intent.getBooleanExtra(EXTRA_USE_TLS, false)
        val authToken = intent.getStringExtra(EXTRA_AUTH_TOKEN)
        val modeName = intent.getStringExtra(EXTRA_MODE) ?: AbrController.QualityMode.AUTO_SMOOTH.name
        val initialMode = runCatching { AbrController.QualityMode.valueOf(modeName) }
            .getOrDefault(AbrController.QualityMode.AUTO_SMOOTH)
        hudExpanded = intent.getBooleanExtra(EXTRA_SHOW_HUD, true)

        rootContainer = findViewById(R.id.rootContainer)
        videoSurface = findViewById(R.id.videoSurface)
        statusOverlay = findViewById(R.id.statusOverlay)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        pillStats = findViewById(R.id.pillStats)
        viewGradeDot = findViewById(R.id.viewGradeDot)
        tvPillSummary = findViewById(R.id.tvPillSummary)
        hudPanel = findViewById(R.id.hudPanel)
        tvHudDetails = findViewById(R.id.tvHudDetails)
        textInputBar = findViewById(R.id.textInputBar)
        editRemoteText = findViewById(R.id.editRemoteText)
        btnNavSpeaker = findViewById(R.id.btnNavSpeaker)
        btnNavMic = findViewById(R.id.btnNavMic)

        hudPanel.visibility = if (hudExpanded) View.VISIBLE else View.GONE

        modeButtons = mapOf(
            AbrController.QualityMode.AUTO_SMOOTH to findViewById(R.id.btnModeSmooth),
            AbrController.QualityMode.AUTO_FHD to findViewById(R.id.btnModeFhd),
            AbrController.QualityMode.TIER_360P to findViewById(R.id.btnMode360),
            AbrController.QualityMode.TIER_540P to findViewById(R.id.btnMode540),
            AbrController.QualityMode.TIER_720P to findViewById(R.id.btnMode720),
            AbrController.QualityMode.TIER_1080P to findViewById(R.id.btnMode1080),
        )

        session = RemoteSession(host, port, initialMode, useTls = useTls, authToken = authToken)
        cameraStreamer = CameraStreamer(this) { facing, w, h, ptsUs, jpeg ->
            session.sendCameraFrame(facing, w, h, ptsUs, jpeg)
        }

        videoSurface.holder.addCallback(this)
        videoSurface.setOnTouchListener { view, event ->
            // Coalesce high-rate (120Hz) ACTION_MOVE events to ~60Hz so touch stays responsive
            if (event.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastTouchMoveMs < 14L) {
                    return@setOnTouchListener true
                }
                lastTouchMoveMs = now
            }
            val pkt = TouchMapper.toTouchPacket(view, event)
            if (pkt != null) {
                session.sendTouch(pkt)
            }
            true
        }

        rootContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitSurfaceToAspectRatio()
        }

        pillStats.setOnClickListener {
            hudExpanded = !hudExpanded
            hudPanel.visibility = if (hudExpanded) View.VISIBLE else View.GONE
        }

        for ((mode, btn) in modeButtons) {
            btn.setOnClickListener {
                session.setQualityMode(mode)
                highlightActiveMode(mode)
            }
        }
        highlightActiveMode(initialMode)

        findViewById<Button>(R.id.btnNavBack).setOnClickListener {
            session.sendSystemAction(Protocol.SYS_BACK)
        }
        findViewById<Button>(R.id.btnNavHome).setOnClickListener {
            session.sendSystemAction(Protocol.SYS_HOME)
        }
        findViewById<Button>(R.id.btnNavRecents).setOnClickListener {
            session.sendSystemAction(Protocol.SYS_RECENTS)
        }
        btnNavSpeaker.setOnClickListener {
            session.setSpeakerEnabled(!session.isSpeakerEnabled())
            updateAudioButtons()
        }
        btnNavMic.setOnClickListener {
            if (session.isMicEnabled()) {
                session.setMicEnabled(false)
                updateAudioButtons()
            } else {
                val granted = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    session.setMicEnabled(true)
                    updateAudioButtons()
                } else {
                    requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        updateAudioButtons()
        findViewById<Button>(R.id.btnNavWake).setOnClickListener {
            session.sendSystemAction(Protocol.SYS_WAKE)
        }
        findViewById<Button>(R.id.btnNavExit).setOnClickListener {
            finish()
        }
        findViewById<Button>(R.id.btnNavKeyboard).setOnClickListener {
            toggleTextInputBar()
        }

        val sendTextAction = {
            val txt = editRemoteText.text?.toString().orEmpty()
            if (txt.isNotEmpty()) {
                session.sendText(txt)
                editRemoteText.setText("")
            }
            hideTextInputBar()
        }
        findViewById<Button>(R.id.btnSendText).setOnClickListener { sendTextAction() }
        editRemoteText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendTextAction()
                true
            } else {
                false
            }
        }

        // Map hardware Back gesture/button to remote Android Back
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (textInputBar.visibility == View.VISIBLE) {
                    hideTextInputBar()
                } else {
                    session.sendSystemAction(Protocol.SYS_BACK)
                }
            }
        })

        observeSession()
        session.start()
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        val holderSurface = videoSurface.holder.surface
        if (holderSurface != null && holderSurface.isValid) {
            session.setSurface(holderSurface)
        } else {
            session.requestKeyframe()
        }
    }

    override fun onDestroy() {
        cameraStreamer.stopCamera()
        session.stop()
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        session.setSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        session.setSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        session.setSurface(null)
    }

    private fun observeSession() {
        lifecycleScope.launch {
            session.state.collect { state ->
                when (state) {
                    is RemoteSession.ConnectionState.Connecting -> {
                        statusOverlay.visibility = View.VISIBLE
                        tvConnectionStatus.text = "Connecting..."
                    }
                    is RemoteSession.ConnectionState.Connected -> {
                        statusOverlay.visibility = View.GONE
                    }
                    is RemoteSession.ConnectionState.Reconnecting -> {
                        statusOverlay.visibility = View.VISIBLE
                        tvConnectionStatus.text = "Reconnecting (#${state.attempt})...\n${state.reason}"
                    }
                    is RemoteSession.ConnectionState.FatalError -> {
                        statusOverlay.visibility = View.VISIBLE
                        tvConnectionStatus.text = "Authentication failed\n${state.reason}\n\nRe-pair from your web dashboard."
                        Toast.makeText(this@StreamActivity, state.reason, Toast.LENGTH_LONG).show()
                    }
                    is RemoteSession.ConnectionState.Disconnected -> {
                        statusOverlay.visibility = View.VISIBLE
                        tvConnectionStatus.text = "Disconnected"
                    }
                }
            }
        }

        lifecycleScope.launch {
            session.videoSize.collect { (w, h) ->
                if (w > 0 && h > 0) {
                    currentVideoWidth = w
                    currentVideoHeight = h
                    fitSurfaceToAspectRatio()
                }
            }
        }

        lifecycleScope.launch {
            session.stats.collect { snap ->
                renderStats(snap)
            }
        }

        lifecycleScope.launch {
            session.cameraRequest.collect { req ->
                if (!req.active) {
                    pendingCameraRequest = null
                    cameraStreamer.stopCamera()
                } else {
                    val granted = ContextCompat.checkSelfPermission(
                        this@StreamActivity, Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        cameraStreamer.startCamera(req.facing, req.width, req.height, req.fps)
                    } else {
                        pendingCameraRequest = req
                        requestCameraPermission.launch(Manifest.permission.CAMERA)
                    }
                }
            }
        }
    }

    private fun renderStats(s: AbrController.Snapshot) {
        val gradeColorRes = when (s.grade) {
            AbrController.NetworkGrade.EXCELLENT -> R.color.grade_excellent
            AbrController.NetworkGrade.GOOD -> R.color.grade_good
            AbrController.NetworkGrade.FAIR -> R.color.grade_fair
            AbrController.NetworkGrade.POOR -> R.color.grade_poor
        }
        viewGradeDot.setBackgroundColor(ContextCompat.getColor(this, gradeColorRes))

        val modeTag = s.mode.shortTag
        val targetMbps = s.targetBitrateBps / 1_000_000f
        tvPillSummary.text = String.format(
            Locale.US,
            "%s · %s · %.1fM · %.0fms",
            modeTag,
            s.tier.label,
            targetMbps,
            s.rttMs,
        )

        highlightActiveMode(s.mode)

        if (hudExpanded) {
            tvHudDetails.text = String.format(
                Locale.US,
                "Res:     %dx%d (%s, %s)\n" +
                    "Bitrate: %.2f Mbps (rx %.2fM)\n" +
                    "FPS:     enc %.1f / dec %.1f (cap %d)\n" +
                    "RTT:     %.1f ms (min %.1f, jit %.1f)\n" +
                    "Pi Q:    %d ms (%d KB) · drops %d\n" +
                    "Audio:   Spk %s · Mic %s · Cam %s\n" +
                    "ABR:     %s",
                s.videoWidth,
                s.videoHeight,
                s.tier.label,
                s.mode.label,
                s.targetBitrateBps / 1_000_000f,
                s.rxBps / 1_000_000f,
                s.encodeFps,
                s.decodeFps,
                s.tier.maxFps,
                s.rttMs,
                s.minRttMs,
                s.jitterMs,
                s.sendQueueMs,
                s.sendQueueBytes / 1024L,
                s.serverDroppedTotal,
                if (session.isSpeakerEnabled()) "ON" else "MUTE",
                if (session.isMicEnabled()) "LIVE" else "OFF",
                when (cameraStreamer.activeFacing) {
                    0 -> "REAR"
                    1 -> "FRONT"
                    else -> "IDLE"
                },
                s.statusNote,
            )
        }
    }

    private fun updateAudioButtons() {
        val spkOn = session.isSpeakerEnabled()
        val micOn = session.isMicEnabled()
        btnNavSpeaker.text = if (spkOn) "🔊" else "🔇"
        btnNavSpeaker.setTextColor(
            ContextCompat.getColor(this, if (spkOn) R.color.accent_blue else R.color.text_secondary)
        )
        btnNavMic.text = if (micOn) "🎙" else "🎤"
        btnNavMic.setTextColor(
            ContextCompat.getColor(this, if (micOn) R.color.grade_poor else R.color.text_secondary)
        )
        btnNavMic.alpha = if (micOn) 1.0f else 0.55f
    }

    private fun highlightActiveMode(active: AbrController.QualityMode) {
        val accent = ContextCompat.getColor(this, R.color.accent_blue)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        for ((mode, btn) in modeButtons) {
            btn.setTextColor(if (mode == active) accent else muted)
        }
    }

    private fun fitSurfaceToAspectRatio() {
        val containerW = rootContainer.width
        val containerH = rootContainer.height
        if (containerW <= 0 || containerH <= 0 || currentVideoWidth <= 0 || currentVideoHeight <= 0) return

        val videoAspect = currentVideoWidth.toFloat() / currentVideoHeight.toFloat()
        val containerAspect = containerW.toFloat() / containerH.toFloat()

        val targetW: Int
        val targetH: Int
        if (containerAspect > videoAspect) {
            targetH = containerH
            targetW = (containerH * videoAspect).toInt()
        } else {
            targetW = containerW
            targetH = (containerW / videoAspect).toInt()
        }

        val lp = videoSurface.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            videoSurface.layoutParams = lp
        }
    }

    private fun toggleTextInputBar() {
        if (textInputBar.visibility == View.VISIBLE) {
            hideTextInputBar()
        } else {
            textInputBar.visibility = View.VISIBLE
            editRemoteText.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(editRemoteText, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideTextInputBar() {
        textInputBar.visibility = View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(editRemoteText.windowToken, 0)
        enableImmersiveMode()
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
