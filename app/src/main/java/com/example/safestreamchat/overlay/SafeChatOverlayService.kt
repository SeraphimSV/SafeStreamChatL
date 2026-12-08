package com.example.safestreamchat.overlay

import android.app.*
import android.app.Service.STOP_FOREGROUND_REMOVE
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.example.safestreamchat.network.TwitchReadOnlyClient
import com.example.safestreamchat.network.YoutubeInnerTubeClient
import com.example.safestreamchat.security.ChatFloodGuard
import com.example.safestreamchat.security.SafeNetworkClient
import kotlinx.coroutines.*
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SafeChatOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var powerManager: PowerManager
    private var chatTextView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var twitchClient: TwitchReadOnlyClient? = null
    private var youtubeClient: YoutubeInnerTubeClient? = null
    private val floodGuard = ChatFloodGuard()
    private val isCleanedUp = AtomicBoolean(false)
    private val sessionCounter = AtomicInteger(0)

    private val incomingQueue = ConcurrentLinkedQueue<Triple<String, String, Boolean>>()
    private val visibleHistory = ArrayDeque<Triple<String, String, Boolean>>(MAX_VISIBLE_MESSAGES)
    private val reusableBuilder = SpannableStringBuilder()
    private var uiRenderJob: Job? = null

    private var portW = 0.85f
    private var portH = 0.28f
    private var portX = 0.08f
    private var portY = 0.08f

    private var landW = 0.42f
    private var landH = 0.40f
    private var landX = 0.04f
    private var landY = 0.90f

    private var isTestModeActive = false
    private var testForceLandscape: Boolean? = null

    companion object {
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_TEXT_SIZE_SP = "text_size_sp"
        const val EXTRA_PORT_W = "port_w"
        const val EXTRA_PORT_H = "port_h"
        const val EXTRA_PORT_X = "port_x"
        const val EXTRA_PORT_Y = "port_y"
        const val EXTRA_LAND_W = "land_w"
        const val EXTRA_LAND_H = "land_h"
        const val EXTRA_LAND_X = "land_x"
        const val EXTRA_LAND_Y = "land_y"
        const val EXTRA_IS_TEST = "is_test"
        const val EXTRA_TEST_LANDSCAPE = "test_landscape"

        const val MIN_TEXT_SIZE_SP = 10f
        const val MAX_TEXT_SIZE_SP = 24f
        const val DEFAULT_TEXT_SIZE_SP = 14f

        private const val CHANNEL_ID = "safe_chat_overlay_silent"
        private const val NOTIF_ID = 1001
        private const val MAX_VISIBLE_MESSAGES = 18
        private const val MAX_TOTAL_RENDER_CHARS = 1400
    }

    override fun onCreate() {
        super.onCreate()
        SafeNetworkClient.init(this)

        if (!startForegroundServiceNotification()) {
            stopSelf()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            cleanUpAndStop()
            return
        }

        powerManager = getSystemService(POWER_SERVICE) as PowerManager
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setupStaticReadOnlyOverlay()
        startUiRenderLoop()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isCleanedUp.get() || !Settings.canDrawOverlays(this) || chatTextView == null || intent == null) {
            return stopSelfAndReturn()
        }

        val platform: String
        val targetId: String
        val safeTextSizeSp: Float
        val isTest: Boolean

        try {
            intent.setExtrasClassLoader(classLoader)
            isTest = intent.getBooleanExtra(EXTRA_IS_TEST, false)
            isTestModeActive = isTest
            testForceLandscape = if (isTest && intent.hasExtra(EXTRA_TEST_LANDSCAPE)) {
                intent.getBooleanExtra(EXTRA_TEST_LANDSCAPE, false)
            } else {
                null
            }

            platform = intent.getStringExtra(EXTRA_PLATFORM) ?: "TEST"
            targetId = intent.getStringExtra(EXTRA_TARGET_ID) ?: "test"

            val rawSize = intent.getFloatExtra(EXTRA_TEXT_SIZE_SP, DEFAULT_TEXT_SIZE_SP)
            safeTextSizeSp = if (rawSize.isFinite()) rawSize.coerceIn(MIN_TEXT_SIZE_SP, MAX_TEXT_SIZE_SP) else DEFAULT_TEXT_SIZE_SP

            val pw = intent.getFloatExtra(EXTRA_PORT_W, portW)
            val ph = intent.getFloatExtra(EXTRA_PORT_H, portH)
            val px = intent.getFloatExtra(EXTRA_PORT_X, portX)
            val py = intent.getFloatExtra(EXTRA_PORT_Y, portY)

            val lw = intent.getFloatExtra(EXTRA_LAND_W, landW)
            val lh = intent.getFloatExtra(EXTRA_LAND_H, landH)
            val lx = intent.getFloatExtra(EXTRA_LAND_X, landX)
            val ly = intent.getFloatExtra(EXTRA_LAND_Y, landY)

            if (pw.isFinite()) portW = pw.coerceIn(0.25f, 0.95f)
            if (ph.isFinite()) portH = ph.coerceIn(0.15f, 0.75f)
            if (px.isFinite()) portX = px.coerceIn(0f, 1f)
            if (py.isFinite()) portY = py.coerceIn(0f, 1f)

            if (lw.isFinite()) landW = lw.coerceIn(0.25f, 0.95f)
            if (lh.isFinite()) landH = lh.coerceIn(0.15f, 0.75f)
            if (lx.isFinite()) landX = lx.coerceIn(0f, 1f)
            if (ly.isFinite()) landY = ly.coerceIn(0f, 1f)
        } catch (_: Exception) {
            return stopSelfAndReturn()
        }

        chatTextView?.textSize = safeTextSizeSp
        applyOverlayGeometry()

        if (isTest) {
            stopAllReaders()
            floodGuard.reset()
            incomingQueue.clear()
            visibleHistory.clear()
            reusableBuilder.clear()
            reusableBuilder.clearSpans()
            builderAppendLine("Seraph", "Test", false, 0)
            reusableBuilder.append("\n")
            builderAppendLine("Seraphim", "тест", false, reusableBuilder.length)
            chatTextView?.text = reusableBuilder
            return START_NOT_STICKY
        }

        if (platform !in setOf("TWITCH", "YOUTUBE") || !Regex("^[a-zA-Z0-9_-]{3,45}$").matches(targetId)) {
            return stopSelfAndReturn()
        }

        stopAllReaders()
        floodGuard.reset()
        incomingQueue.clear()
        visibleHistory.clear()
        reusableBuilder.clear()
        reusableBuilder.clearSpans()
        chatTextView?.text = ""

        val sessionId = sessionCounter.incrementAndGet()
        startChatReader(platform, targetId, sessionId)
        return START_NOT_STICKY
    }

    private fun setupStaticReadOnlyOverlay() {
        val textView = TextView(this).apply {
            setBackgroundColor(Color.argb(125, 0, 0, 0))
            gravity = Gravity.BOTTOM or Gravity.START
            movementMethod = null
            autoLinkMask = 0
            linksClickable = false
            isClickable = false
            isLongClickable = false
            isContextClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            isHovered = false
            setTextIsSelectable(false)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            textSize = DEFAULT_TEXT_SIZE_SP
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 1.5f, 1.5f, Color.BLACK)
            setPadding(20, 14, 20, 14)
            setLineSpacing(8f, 1.05f)
        }

        val params = WindowManager.LayoutParams(
            400,
            300,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 0.85f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            windowManager.addView(textView, params)
            chatTextView = textView
            layoutParams = params
            applyOverlayGeometry()
        } catch (_: Exception) {
            cleanUpAndStop()
        }
    }
    private fun applyOverlayGeometry() {
        val view = chatTextView ?: return
        val params = layoutParams ?: return
        val systemLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useLandscapeProfile = testForceLandscape ?: systemLandscape

        val dm = resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        val longSide = maxOf(dm.widthPixels, dm.heightPixels)
        val screenW = if (systemLandscape) longSide else shortSide
        val screenH = if (systemLandscape) shortSide else longSide

        val activeW = if (useLandscapeProfile) landW else portW
        val activeH = if (useLandscapeProfile) landH else portH
        val activeX = if (useLandscapeProfile) landX else portX
        val activeY = if (useLandscapeProfile) landY else portY

        val targetW = if (useLandscapeProfile) longSide else shortSide
        val targetH = if (useLandscapeProfile) shortSide else longSide
        val scale = if (useLandscapeProfile && !systemLandscape) (shortSide.toFloat() / longSide.toFloat()) else 1f
        val boxW = (targetW * activeW * scale).toInt().coerceIn(160, screenW)
        val boxH = (targetH * activeH * scale).toInt().coerceIn(100, screenH)
        val maxX = (screenW - boxW).coerceAtLeast(0)
        val maxY = (screenH - boxH).coerceAtLeast(0)

        params.width = boxW
        params.height = boxH
        params.gravity = Gravity.TOP or Gravity.START
        params.x = (maxX * activeX).toInt().coerceIn(0, maxX)
        params.y = (maxY * activeY).toInt().coerceIn(0, maxY)

        view.setBackgroundColor(if (isTestModeActive) Color.argb(175, 13, 71, 161) else Color.argb(125, 0, 0, 0))

        if (view.isAttachedToWindow) {
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        testForceLandscape = null
        applyOverlayGeometry()
    }

    fun enqueueSafeMessage(author: String, text: String, isSystem: Boolean = false, bypassCooldown: Boolean = false) {
        if (!floodGuard.allowMessage(author, text, isSystem, bypassCooldown)) {
            return
        }
        while (incomingQueue.size >= MAX_VISIBLE_MESSAGES) {
            incomingQueue.poll()
        }
        incomingQueue.offer(Triple(author, text, isSystem))
    }
    private fun startUiRenderLoop() {
        uiRenderJob = serviceScope.launch {
            while (isActive) {
                if (incomingQueue.isNotEmpty()) {
                    var updated = false
                    while (incomingQueue.isNotEmpty()) {
                        val msg = incomingQueue.poll() ?: break
                        if (visibleHistory.size >= MAX_VISIBLE_MESSAGES) {
                            visibleHistory.removeFirst()
                        }
                        visibleHistory.addLast(msg)
                        updated = true
                    }

                    var totalChars = 0
                    for (item in visibleHistory) {
                        totalChars += item.first.length + item.second.length + 3
                    }
                    while (totalChars > MAX_TOTAL_RENDER_CHARS && visibleHistory.size > 1) {
                        val removed = visibleHistory.removeFirst()
                        totalChars -= (removed.first.length + removed.second.length + 3)
                    }

                    if (updated) {
                        reusableBuilder.clear()
                        reusableBuilder.clearSpans()
                        visibleHistory.forEachIndexed { index, (author, text, isSystem) ->
                            val start = reusableBuilder.length
                            builderAppendLine(author, text, isSystem, start)
                            if (index < visibleHistory.size - 1) {
                                reusableBuilder.append("\n")
                            }
                        }
                        chatTextView?.text = reusableBuilder
                    }
                }
                val isScreenOn = try { powerManager.isInteractive } catch (_: Exception) { true }
                delay(if (isScreenOn) 90L else 1500L)
            }
        }
    }

    private fun builderAppendLine(author: String, text: String, isSystem: Boolean, start: Int) {
        reusableBuilder.append(author)
        reusableBuilder.setSpan(StyleSpan(Typeface.BOLD), start, reusableBuilder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        reusableBuilder.setSpan(
            ForegroundColorSpan(if (isSystem) Color.YELLOW else Color.parseColor("#4FC3F7")),
            start,
            reusableBuilder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        reusableBuilder.append(": ").append(text)
    }

    private fun startChatReader(platform: String, targetId: String, sessionId: Int) {
        when (platform) {
            "TWITCH" -> {
                twitchClient = TwitchReadOnlyClient(
                    channel = targetId,
                    onMessage = { author, text, isInit ->
                        if (sessionCounter.get() == sessionId) enqueueSafeMessage(author, text, false, isInit)
                    },
                    onStatus = { status ->
                        if (sessionCounter.get() == sessionId) enqueueSafeMessage("[APP]", status, true, false)
                    }
                ).also { it.start(serviceScope) }
            }
            "YOUTUBE" -> {
                youtubeClient = YoutubeInnerTubeClient(
                    videoId = targetId,
                    onMessage = { author, text, isInit ->
                        if (sessionCounter.get() == sessionId) enqueueSafeMessage(author, text, false, isInit)
                    },
                    onStatus = { status ->
                        if (sessionCounter.get() == sessionId) enqueueSafeMessage("[APP]", status, true, false)
                    }
                ).also { it.start(serviceScope) }
            }
        }
    }
    private fun stopAllReaders() {
        twitchClient?.stop()
        twitchClient = null
        youtubeClient?.stop()
        youtubeClient = null
        SafeNetworkClient.cancelAllActiveConnections()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        cleanUpAndStop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        cleanUpAndStop()
        super.onDestroy()
    }

    private fun cleanUpAndStop() {
        if (!isCleanedUp.compareAndSet(false, true)) return
        stopAllReaders()
        floodGuard.reset()
        uiRenderJob?.cancel()
        incomingQueue.clear()
        visibleHistory.clear()
        reusableBuilder.clear()
        reusableBuilder.clearSpans()
        serviceScope.cancel()

        chatTextView?.let { view ->
            if (view.isAttachedToWindow) {
                try {
                    windowManager.removeViewImmediate(view)
                } catch (_: Exception) {
                }
            }
        }
        chatTextView = null
        layoutParams = null

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun stopSelfAndReturn(): Int {
        stopSelf()
        return START_NOT_STICKY
    }

    private fun startForegroundServiceNotification(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Оверлей чата",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                enableVibration(false)
                setSound(null, null)
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Чат стрима активен")
            .setContentText("Смахните из недавних, чтобы убрать оверлей")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()

        return try {
            startForeground(NOTIF_ID, notification)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}