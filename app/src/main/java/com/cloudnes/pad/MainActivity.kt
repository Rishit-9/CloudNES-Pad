package com.cloudnes.pad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private var wsServer: NesPadServer? = null
    private lateinit var tvStatus: TextView
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())

    private var isJoystickMode = false
    private var isEditMode = false
    private var currentScale = 1.0f
    private val scaleSteps = listOf(0.85f, 1.0f, 1.15f, 1.3f)
    private val activeDirections = mutableSetOf<String>()

    private var turboA = false
    private var turboB = false
    private var turboPhase = false

    private val turboRunnable = object : Runnable {
        override fun run() {
            turboPhase = !turboPhase
            if (turboA) sendBtn("A", turboPhase)
            if (turboB) sendBtn("B", turboPhase)
            handler.postDelayed(this, 35)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

        styleRoundedViews()
        setupStandardButton(R.id.btnSelect, "SELECT")
        setupStandardButton(R.id.btnStart, "START")
        setupStandardButton(R.id.btnB, "B")
        setupStandardButton(R.id.btnA, "A")
        setupTurboButton(R.id.btnTurboA, isA = true)
        setupTurboButton(R.id.btnTurboB, isA = false)
        setupDpadZone()
        setupJoystickZone()
        setupTopControls()
        restoreSavedLayout()

        handler.post(turboRunnable)
        startLocalServer()
    }

    private fun styleRoundedViews() {
        val circleIds = listOf(R.id.btnA, R.id.btnB, R.id.btnTurboA, R.id.btnTurboB, R.id.joystickKnob)
        circleIds.forEach { id ->
            val v = findViewById<View>(id)
            val color = when (id) {
                R.id.btnA, R.id.btnB -> 0xFFDA3633.toInt()
                R.id.btnTurboA, R.id.btnTurboB -> 0xFF8B2635.toInt()
                else -> 0xFF58A6FF.toInt()
            }
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
        }
        val joyBg = findViewById<View>(R.id.joystickContainer)
        joyBg.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF161B22.toInt())
            setStroke(4, 0xFF30363D.toInt())
        }
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )
    }

    private fun sendBtn(code: String, down: Boolean) {
        wsServer?.broadcast("""{"btn":"$code","down":$down}""")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStandardButton(viewId: Int, code: String) {
        val btn = findViewById<TextView>(viewId)
        btn.setOnTouchListener { v, event ->
            if (isEditMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    v.alpha = 0.55f
                    pulseHaptic()
                    sendBtn(code, true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1.0f
                    sendBtn(code, false)
                }
            }
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTurboButton(viewId: Int, isA: Boolean) {
        val btn = findViewById<TextView>(viewId)
        btn.setOnTouchListener { v, event ->
            if (isEditMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    v.alpha = 0.55f
                    pulseHaptic()
                    if (isA) turboA = true else turboB = true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1.0f
                    if (isA) {
                        turboA = false
                        sendBtn("A", false)
                    } else {
                        turboB = false
                        sendBtn("B", false)
                    }
                }
            }
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDpadZone() {
        val dpad = findViewById<RelativeLayout>(R.id.dpadContainer)
        val btnUp = findViewById<View>(R.id.btnUp)
        val btnDown = findViewById<View>(R.id.btnDown)
        val btnLeft = findViewById<View>(R.id.btnLeft)
        val btnRight = findViewById<View>(R.id.btnRight)

        dpad.setOnTouchListener { v, event ->
            if (isEditMode) return@setOnTouchListener false
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                updateDirections(emptySet(), btnUp, btnDown, btnLeft, btnRight)
                return@setOnTouchListener true
            }
            val cx = v.width / 2f
            val cy = v.height / 2f
            val dx = event.x - cx
            val dy = event.y - cy
            val deadzone = v.width * 0.12f

            val nextDirs = mutableSetOf<String>()
            if (dy < -deadzone) nextDirs.add("UP")
            if (dy > deadzone) nextDirs.add("DOWN")
            if (dx < -deadzone) nextDirs.add("LEFT")
            if (dx > deadzone) nextDirs.add("RIGHT")

            updateDirections(nextDirs, btnUp, btnDown, btnLeft, btnRight)
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupJoystickZone() {
        val container = findViewById<FrameLayout>(R.id.joystickContainer)
        val knob = findViewById<View>(R.id.joystickKnob)

        container.setOnTouchListener { v, event ->
            if (isEditMode) return@setOnTouchListener false
            val cx = v.width / 2f
            val cy = v.height / 2f
            val maxRadius = (v.width - knob.width) / 2f

            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                knob.translationX = 0f
                knob.translationY = 0f
                updateDirections(emptySet(), null, null, null, null)
                return@setOnTouchListener true
            }

            val dx = event.x - cx
            val dy = event.y - cy
            val dist = hypot(dx, dy)
            val clampedDist = dist.coerceAtMost(maxRadius)
            val angle = atan2(dy, dx)

            knob.translationX = cos(angle) * clampedDist
            knob.translationY = sin(angle) * clampedDist

            val threshold = maxRadius * 0.35f
            val nextDirs = mutableSetOf<String>()
            if (dy < -threshold) nextDirs.add("UP")
            if (dy > threshold) nextDirs.add("DOWN")
            if (dx < -threshold) nextDirs.add("LEFT")
            if (dx > threshold) nextDirs.add("RIGHT")

            updateDirections(nextDirs, null, null, null, null)
            true
        }
    }

    private fun updateDirections(
        nextDirs: Set<String>,
        upView: View?,
        downView: View?,
        leftView: View?,
        rightView: View?
    ) {
        val added = nextDirs - activeDirections
        val removed = activeDirections - nextDirs

        if (added.isNotEmpty()) pulseHaptic()
        added.forEach { sendBtn(it, true) }
        removed.forEach { sendBtn(it, false) }

        activeDirections.clear()
        activeDirections.addAll(nextDirs)

        upView?.alpha = if ("UP" in activeDirections) 0.55f else 1.0f
        downView?.alpha = if ("DOWN" in activeDirections) 0.55f else 1.0f
        leftView?.alpha = if ("LEFT" in activeDirections) 0.55f else 1.0f
        rightView?.alpha = if ("RIGHT" in activeDirections) 0.55f else 1.0f
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTopControls() {
        val btnMode = findViewById<Button>(R.id.btnModeToggle)
        val btnEdit = findViewById<Button>(R.id.btnEditLayout)
        val btnScale = findViewById<Button>(R.id.btnScaleToggle)
        val btnReset = findViewById<Button>(R.id.btnResetLayout)

        val dpad = findViewById<View>(R.id.dpadContainer)
        val joy = findViewById<View>(R.id.joystickContainer)

        val leftZone = findViewById<View>(R.id.leftControlZone)
        val centerZone = findViewById<View>(R.id.centerButtonsZone)
        val rightZone = findViewById<View>(R.id.rightButtonsZone)

        btnMode.setOnClickListener {
            isJoystickMode = !isJoystickMode
            btnMode.text = if (isJoystickMode) "MODE: STICK" else "MODE: D-PAD"
            dpad.visibility = if (isJoystickMode) View.GONE else View.VISIBLE
            joy.visibility = if (isJoystickMode) View.VISIBLE else View.GONE
            getSharedPreferences("pad_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("joystick_mode", isJoystickMode)
                .apply()
        }

        btnEdit.setOnClickListener {
            isEditMode = !isEditMode
            btnEdit.text = if (isEditMode) "SAVE LAYOUT" else "EDIT LAYOUT"
            btnScale.visibility = if (isEditMode) View.VISIBLE else View.GONE
            btnReset.visibility = if (isEditMode) View.VISIBLE else View.GONE

            val zones = listOf(leftZone to "left", centerZone to "center", rightZone to "right")
            zones.forEach { (view, tag) ->
                if (isEditMode) {
                    view.alpha = 0.85f
                    makeDraggable(view, tag)
                } else {
                    view.alpha = 1.0f
                    view.setOnTouchListener(null)
                }
            }
            if (!isEditMode) {
                setupDpadZone()
                setupJoystickZone()
            }
        }

        btnScale.setOnClickListener {
            val nextIdx = (scaleSteps.indexOf(currentScale) + 1) % scaleSteps.size
            currentScale = scaleSteps[nextIdx]
            applyZoneScale(currentScale)
            btnScale.text = "SIZE: ${(currentScale * 100).toInt()}%"
            getSharedPreferences("pad_prefs", Context.MODE_PRIVATE)
                .edit()
                .putFloat("zone_scale", currentScale)
                .apply()
        }

        btnReset.setOnClickListener {
            getSharedPreferences("pad_prefs", Context.MODE_PRIVATE).edit().clear().apply()
            currentScale = 1.0f
            btnScale.text = "SIZE: 100%"
            applyZoneScale(1.0f)
            leftZone.translationX = 0f
            leftZone.translationY = 0f
            centerZone.translationX = 0f
            centerZone.translationY = 0f
            rightZone.translationX = 0f
            rightZone.translationY = 0f
        }
    }

    private fun applyZoneScale(scale: Float) {
        listOf(R.id.leftControlZone, R.id.centerButtonsZone, R.id.rightButtonsZone).forEach { id ->
            val v = findViewById<View>(id)
            v.scaleX = scale
            v.scaleY = scale
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(target: View, keyPrefix: String) {
        var dX = 0f
        var dY = 0f
        target.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = v.translationX - event.rawX
                    dY = v.translationY - event.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    v.translationX = event.rawX + dX
                    v.translationY = event.rawY + dY
                }
                MotionEvent.ACTION_UP -> {
                    getSharedPreferences("pad_prefs", Context.MODE_PRIVATE).edit()
                        .putFloat("${keyPrefix}_tx", v.translationX)
                        .putFloat("${keyPrefix}_ty", v.translationY)
                        .apply()
                }
            }
            true
        }
    }

    private fun restoreSavedLayout() {
        val prefs = getSharedPreferences("pad_prefs", Context.MODE_PRIVATE)
        isJoystickMode = prefs.getBoolean("joystick_mode", false)
        findViewById<Button>(R.id.btnModeToggle).text = if (isJoystickMode) "MODE: STICK" else "MODE: D-PAD"
        findViewById<View>(R.id.dpadContainer).visibility = if (isJoystickMode) View.GONE else View.VISIBLE
        findViewById<View>(R.id.joystickContainer).visibility = if (isJoystickMode) View.VISIBLE else View.GONE

        currentScale = prefs.getFloat("zone_scale", 1.0f)
        findViewById<Button>(R.id.btnScaleToggle).text = "SIZE: ${(currentScale * 100).toInt()}%"
        applyZoneScale(currentScale)

        val zones = listOf(
            findViewById<View>(R.id.leftControlZone) to "left",
            findViewById<View>(R.id.centerButtonsZone) to "center",
            findViewById<View>(R.id.rightButtonsZone) to "right"
        )
        zones.forEach { (view, prefix) ->
            view.translationX = prefs.getFloat("${prefix}_tx", 0f)
            view.translationY = prefs.getFloat("${prefix}_ty", 0f)
        }
    }

    private fun pulseHaptic() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(VibrationEffect.createOneShot(14, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(14)
        }
    }

    private fun startLocalServer() {
        val ip = getLocalWifiIp()
        wsServer = NesPadServer(8080) { connectedCount ->
            runOnUiThread {
                tvStatus.text = if (connectedCount > 0) "TV Connected • $ip" else "Wi-Fi Ready • $ip"
            }
        }
        wsServer?.isReuseAddr = true
        wsServer?.start()
        tvStatus.text = "Wi-Fi Ready • $ip"
    }

    private fun getLocalWifiIp(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: "Unknown IP"
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return "Check Wi-Fi"
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(turboRunnable)
        try {
            wsServer?.stop()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    inner class NesPadServer(
        port: Int,
        private val onClientChange: (Int) -> Unit
    ) : WebSocketServer(InetSocketAddress(port)) {

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            onClientChange(connections.size)
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            onClientChange(connections.size)
        }

        override fun onMessage(conn: WebSocket, message: String) {}

        override fun onError(conn: WebSocket?, ex: Exception) {}

        override fun onStart() {}
    }
}
