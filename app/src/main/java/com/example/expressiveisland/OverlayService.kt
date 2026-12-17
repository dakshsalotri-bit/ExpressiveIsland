package com.example.expressiveisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

// ===========================================================================
// OverlayService: owns the floating island window
// ===========================================================================

class OverlayService : Service(), IslandBus.Listener, SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        @Volatile
        var isRunning: Boolean = false

        const val ACTION_REFRESH_GLASS = "com.example.expressiveisland.ACTION_REFRESH_GLASS"

        private const val CHANNEL_ID = "island_service"
        private const val NOTIFICATION_ID = 4242
        private const val AUTO_COLLAPSE_MS = 4200L

        private val ISLAND_BG = Color.parseColor("#121417")
        private val GREEN = Color.parseColor("#2EF2B0")
        private val ORANGE = Color.parseColor("#FFB020")
        private val RED = Color.parseColor("#FF5A5F")
        private val YELLOW = Color.parseColor("#FFD60A")
        private val CYAN = Color.parseColor("#35D6FF")
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var wm: WindowManager
    private lateinit var audio: AudioManager
    private lateinit var params: WindowManager.LayoutParams
    private var root: View? = null
    private var attached = false

    // ---- views ---------------------------------------------------------------
    private lateinit var islandCard: FrameLayout
    private lateinit var glowView: GlowView
    private lateinit var compactLayout: LinearLayout
    private lateinit var compactIcon: ImageView
    private lateinit var compactText: TextView
    private lateinit var compactEq: EqualizerView
    private lateinit var expandedLayout: LinearLayout
    private lateinit var headerRow: LinearLayout
    private lateinit var expIcon: ImageView
    private lateinit var expApp: TextView
    private lateinit var expTitle: TextView
    private lateinit var expSubtitle: TextView
    private lateinit var expBar: ThinBarView
    private lateinit var mediaControls: LinearLayout
    private lateinit var btnPrev: ImageView
    private lateinit var btnPlay: ImageView
    private lateinit var btnNext: ImageView
    private lateinit var timerControls: LinearLayout
    private lateinit var btnTimerAdd: TextView
    private lateinit var btnTimerStop: TextView
    private lateinit var notifControls: LinearLayout
    private lateinit var btnClear: TextView
    private lateinit var btnOpen: TextView
    private lateinit var quickPanel: LinearLayout
    private lateinit var quickVolIcon: ImageView
    private lateinit var quickSunIcon: ImageView
    private lateinit var seekVolume: SeekBar
    private lateinit var seekBrightness: SeekBar
    private lateinit var quickTorchRow: LinearLayout
    private lateinit var quickTorchIcon: ImageView
    private lateinit var quickTorchText: TextView

    // ---- calibration (dp) ----------------------------------------------------
    private var prefW = IslandPrefs.DEF_WIDTH
    private var prefH = IslandPrefs.DEF_HEIGHT
    private var prefX = IslandPrefs.DEF_X
    private var prefY = IslandPrefs.DEF_Y

    // ---- island state --------------------------------------------------------
    private var expanded = false
    private var quickMode = false
    private var userPinned = false
    private var currentKey: String? = null
    private var sorted: List<IslandCard> = emptyList()

    private var curW = 0f
    private var curH = 0f
    private var curR = 0f
    private var cornerPx = 0f
    private var sizeAnimator: ValueAnimator? = null

    private val expandInterpolator = SpringInterpolator(0.62f)
    private val collapseInterpolator = SpringInterpolator(0.85f)
    private val reshapeInterpolator = SpringInterpolator(0.78f)

    // ---- touch tracking ------------------------------------------------------
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var longFired = false
    private var swiped = false
    private var lastSwipeAt = 0L
    private var touchSlop = 0
    private var swipeDistance = 0

    // ---- battery -------------------------------------------------------------
    private var plugged = false
    private var percent = 0
    private var batteryStatus = BatteryManager.BATTERY_STATUS_UNKNOWN
    private var plugType = 0

    // ---- torch ---------------------------------------------------------------
    private var cameraManager: CameraManager? = null
    private var torchId: String? = null
    private var torchOn = false

    private var tickerRunning = false

    private val autoCollapse = Runnable {
        if (expanded && !userPinned) collapse()
    }

    private val longPressRunnable = Runnable {
        if (!moved && !swiped) {
            longFired = true
            islandCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress()
        }
    }

    private val touchListener = View.OnTouchListener { v, ev -> handleTouch(v, ev) }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            if (needsTick()) {
                mainHandler.postDelayed(this, 1000L)
            } else {
                tickerRunning = false
            }
        }
    }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torchId) {
                torchOn = enabled
                updateTorchUi()
            }
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> handleBattery(intent, false)
                Intent.ACTION_POWER_CONNECTED -> setPlugged(true, true)
                Intent.ACTION_POWER_DISCONNECTED -> setPlugged(false, false)
            }
        }
    }

    // =======================================================================
    // Service lifecycle
    // =======================================================================

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        startAsForeground()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        swipeDistance = dp(36)

        if (!buildOverlay()) {
            stopSelf()
            return
        }

        setupTorch()
        registerBattery()
        IslandPrefs.prefs(this).registerOnSharedPreferenceChangeListener(this)
        IslandBus.addListener(this)
        onIslandChanged(null, false, false)

        val pending = IslandBus.consumePendingPopUp()
        if (pending != null) {
            mainHandler.post {
                val c = IslandBus.find(pending)
                if (c != null) onIslandChanged(c, true, true)
            }
        }
        ensureTicker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_GLASS && ::islandCard.isInitialized) {
            applyGlassStyle()
        }
        return if (root == null) {
            stopSelf()
            START_NOT_STICKY
        } else {
            START_STICKY
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (root == null) return
        val landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        root?.visibility = if (landscape) View.GONE else View.VISIBLE
        if (expanded) collapse()
        snapCompact()
        applyPosition()
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        tickerRunning = false
        sizeAnimator?.cancel()
        if (root != null) {
            IslandBus.removeListener(this)
            IslandPrefs.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
            try {
                unregisterReceiver(batteryReceiver)
            } catch (e: Exception) {
            }
            try {
                cameraManager?.unregisterTorchCallback(torchCallback)
            } catch (e: Exception) {
            }
            if (attached) {
                try {
                    root?.let { wm.removeView(it) }
                } catch (e: Exception) {
                }
            }
            attached = false
            root = null
        }
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Island service", NotificationManager.IMPORTANCE_MIN)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Expressive Island is running")
            .setContentText("Tap to open settings")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // =======================================================================
    // Helpers
    // =======================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    private fun compactW(): Int = dp(prefW)

    private fun compactH(): Int = dp(prefH)

    private fun expandedW(): Int {
        val screenW = resources.displayMetrics.widthPixels
        return max(compactW(), min(screenW - dp(24), dp(380)))
    }

    private fun loadPrefs() {
        prefW = IslandPrefs.intVal(this, IslandPrefs.KEY_WIDTH, IslandPrefs.DEF_WIDTH)
        prefH = IslandPrefs.intVal(this, IslandPrefs.KEY_HEIGHT, IslandPrefs.DEF_HEIGHT)
        prefX = IslandPrefs.intVal(this, IslandPrefs.KEY_X, IslandPrefs.DEF_X)
        prefY = IslandPrefs.intVal(this, IslandPrefs.KEY_Y, IslandPrefs.DEF_Y)
    }

    private fun pillBg(color: Int, radiusDp: Float): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dpF(radiusDp)
        return d
    }

    private fun circleBg(color: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(color)
        return d
    }

    private fun clipRound(view: View, radiusDp: Float?) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                val r = if (radiusDp == null) min(v.width, v.height) / 2f else dpF(radiusDp)
                outline.setRoundRect(0, 0, v.width, v.height, r)
            }
        }
        view.clipToOutline = true
    }

    private fun currentCard(): IslandCard? = sorted.firstOrNull { it.key == currentKey }

    private fun keepOpen() {
        userPinned = true
        mainHandler.removeCallbacks(autoCollapse)
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    // =======================================================================
    // Window + view construction
    // =======================================================================

    private fun buildOverlay(): Boolean {
        loadPrefs()

        val themed = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)
        val v = LayoutInflater.from(themed).inflate(R.layout.overlay_island, null)

        islandCard = v.findViewById(R.id.islandCard)
        glowView = v.findViewById(R.id.glowView)
        compactLayout = v.findViewById(R.id.compactLayout)
        compactIcon = v.findViewById(R.id.compactIcon)
        compactText = v.findViewById(R.id.compactText)
        compactEq = v.findViewById(R.id.compactEq)
        expandedLayout = v.findViewById(R.id.expandedLayout)
        headerRow = v.findViewById(R.id.headerRow)
        expIcon = v.findViewById(R.id.expIcon)
        expApp = v.findViewById(R.id.expApp)
        expTitle = v.findViewById(R.id.expTitle)
        expSubtitle = v.findViewById(R.id.expSubtitle)
        expBar = v.findViewById(R.id.expBar)
        mediaControls = v.findViewById(R.id.mediaControls)
        btnPrev = v.findViewById(R.id.btnPrev)
        btnPlay = v.findViewById(R.id.btnPlay)
        btnNext = v.findViewById(R.id.btnNext)
        timerControls = v.findViewById(R.id.timerControls)
        btnTimerAdd = v.findViewById(R.id.btnTimerAdd)
        btnTimerStop = v.findViewById(R.id.btnTimerStop)
        notifControls = v.findViewById(R.id.notifControls)
        btnClear = v.findViewById(R.id.btnClear)
        btnOpen = v.findViewById(R.id.btnOpen)
        quickPanel = v.findViewById(R.id.quickPanel)
        quickVolIcon = v.findViewById(R.id.quickVolIcon)
        quickSunIcon = v.findViewById(R.id.quickSunIcon)
        seekVolume = v.findViewById(R.id.seekVolume)
        seekBrightness = v.findViewById(R.id.seekBrightness)
        quickTorchRow = v.findViewById(R.id.quickTorchRow)
        quickTorchIcon = v.findViewById(R.id.quickTorchIcon)
        quickTorchText = v.findViewById(R.id.quickTorchText)

        // Rounded clipping for the pill and its icons
        islandCard.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
            }
        }
        islandCard.clipToOutline = true
        applyGlassStyle()
        clipRound(compactIcon, null)
        clipRound(expIcon, 12f)

        // Static drawables and button backgrounds
        btnPrev.setImageDrawable(GlyphDrawable(GlyphDrawable.PREV, Color.WHITE))
        btnNext.setImageDrawable(GlyphDrawable(GlyphDrawable.NEXT, Color.WHITE))
        btnPlay.background = circleBg(Color.WHITE)
        btnTimerAdd.background = pillBg(0x33FFFFFF, 20f)
        btnTimerStop.background = pillBg(0x33FFFFFF, 20f)
        btnClear.background = pillBg(0x33FFFFFF, 20f)
        btnOpen.background = pillBg(Color.WHITE, 20f)
        quickTorchRow.background = pillBg(0x26FFFFFF, 16f)
        quickVolIcon.setImageDrawable(GlyphDrawable(GlyphDrawable.VOLUME, Color.WHITE))
        quickSunIcon.setImageDrawable(GlyphDrawable(GlyphDrawable.SUN, YELLOW))

        // Tapping the app icon inside the expanded island opens the active card's app
        expIcon.setOnClickListener {
            val active = currentCard()
            if (active != null && active.key != IslandBus.CARD_TORCH) {
                launchCardApp(active)
                collapse()
            }
        }

        // Click handlers for the expanded controls
        btnPrev.setOnClickListener {
            keepOpen()
            IslandBus.mediaController?.transportControls?.skipToPrevious()
        }
        btnNext.setOnClickListener {
            keepOpen()
            IslandBus.mediaController?.transportControls?.skipToNext()
        }
        btnPlay.setOnClickListener {
            keepOpen()
            val controller = IslandBus.mediaController
            if (controller != null) {
                if (IslandBus.find(IslandBus.CARD_MEDIA)?.isPlaying == true) {
                    controller.transportControls.pause()
                } else {
                    controller.transportControls.play()
                }
            }
        }
        btnTimerAdd.setOnClickListener {
            keepOpen()
            IslandBus.addRestSeconds(30)
        }
        btnTimerStop.setOnClickListener {
            IslandBus.remove(IslandBus.CARD_REST_TIMER)
        }
        btnOpen.setOnClickListener {
            launchCardApp(currentCard())
            collapse()
        }
        btnClear.setOnClickListener {
            val c = currentCard()
            if (c != null) {
                val sk = c.sbnKey
                if (sk != null) {
                    try {
                        IslandNotificationListener.instance?.cancelNotification(sk)
                    } catch (e: Exception) {
                    }
                }
                IslandBus.remove(c.key)
            }
        }
        quickTorchRow.setOnClickListener {
            keepOpen()
            toggleTorch(false)
        }

        seekVolume.max = max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        seekVolume.setOnSeekBarChangeListener(UserSeek { p ->
            try {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0)
            } catch (e: Exception) {
            }
        })
        seekBrightness.max = 255
        seekBrightness.setOnSeekBarChangeListener(UserSeek { p ->
            try {
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, max(10, p))
            } catch (e: Exception) {
            }
        })
        seekBrightness.setOnTouchListener { _, ev ->
            if (Settings.System.canWrite(this)) {
                false
            } else {
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    openWriteSettings()
                    collapse()
                }
                true
            }
        }

        islandCard.setOnTouchListener(touchListener)

        // Window parameters
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.title = "ExpressiveIsland"
        params.x = dp(prefX)
        params.y = dp(prefY)
        if (Build.VERSION.SDK_INT >= 30) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        root = v
        curW = compactW().toFloat()
        curH = compactH().toFloat()
        curR = curH / 2f
        applyCompactMetrics()
        applySize()

        try {
            wm.addView(v, params)
            attached = true
        } catch (e: Exception) {
            root = null
            return false
        }
        if (isLandscape()) v.visibility = View.GONE
        return true
    }

    private inner class UserSeek(private val onUser: (Int) -> Unit) : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onUser(progress)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) {
            keepOpen()
        }

        override fun onStopTrackingTouch(seekBar: SeekBar?) {
        }
    }

    // =======================================================================
    // Size / position animation (spring-like ValueAnimator)
    // =======================================================================

    private fun applyCompactMetrics() {
        val s = max(dp(14), compactH() - dp(12))
        val lp = compactIcon.layoutParams
        lp.width = s
        lp.height = s
        compactIcon.layoutParams = lp
    }

    private fun applySize() {
        val lp = islandCard.layoutParams
        lp.width = max(1, curW.roundToInt())
        lp.height = max(1, curH.roundToInt())
        islandCard.layoutParams = lp
        cornerPx = min(curR, curH / 2f)
        islandCard.invalidateOutline()

        val nx = clampedX()
        if (nx != params.x) {
            params.x = nx
            updateWindow()
        }
    }

    private fun clampedX(): Int {
        val screenW = resources.displayMetrics.widthPixels
        val maxShift = max(0, ((screenW - curW) / 2f).toInt())
        return dp(prefX).coerceIn(-maxShift, maxShift)
    }

    private fun applyPosition() {
        params.y = dp(prefY)
        params.x = clampedX()
        updateWindow()
    }

    private fun updateWindow() {
        if (!attached) return
        try {
            root?.let { wm.updateViewLayout(it, params) }
        } catch (e: Exception) {
        }
    }

    private fun snapCompact() {
        sizeAnimator?.cancel()
        curW = compactW().toFloat()
        curH = compactH().toFloat()
        curR = curH / 2f
        applyCompactMetrics()
        applySize()
    }

    private fun animateTo(tw: Float, th: Float, tr: Float, duration: Long, interpolator: TimeInterpolator) {
        sizeAnimator?.cancel()
        val fw = curW
        val fh = curH
        val fr = curR
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = duration
        anim.interpolator = interpolator
        anim.addUpdateListener { a ->
            val f = a.animatedValue as Float
            curW = fw + (tw - fw) * f
            curH = fh + (th - fh) * f
            curR = fr + (tr - fr) * f.coerceIn(0f, 1f)
            applySize()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false

            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (!cancelled) {
                    curW = tw
                    curH = th
                    curR = tr
                    applySize()
                }
            }
        })
        sizeAnimator = anim
        anim.start()
    }

    private fun measureExpandedHeight(w: Int): Int {
        expandedLayout.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels / 2, View.MeasureSpec.AT_MOST)
        )
        return max(expandedLayout.measuredHeight, compactH())
    }

    private fun animateExpandedHeight() {
        val w = expandedW()
        val h = measureExpandedHeight(w)
        animateTo(w.toFloat(), h.toFloat(), dpF(30f), 420L, reshapeInterpolator)
    }

    private fun crossFade(toExpanded: Boolean) {
        expandedLayout.animate().cancel()
        compactLayout.animate().cancel()
        expandedLayout.translationX = 0f
        compactLayout.translationX = 0f
        if (toExpanded) {
            expandedLayout.visibility = View.VISIBLE
            expandedLayout.animate().alpha(1f).setStartDelay(90L).setDuration(230L).start()
            compactLayout.animate().alpha(0f).setStartDelay(0L).setDuration(120L).withEndAction {
                if (expanded) compactLayout.visibility = View.INVISIBLE
            }.start()
        } else {
            compactLayout.visibility = View.VISIBLE
            compactLayout.animate().alpha(1f).setStartDelay(150L).setDuration(220L).start()
            expandedLayout.animate().alpha(0f).setStartDelay(0L).setDuration(110L).withEndAction {
                if (!expanded) expandedLayout.visibility = View.GONE
            }.start()
        }
    }

    // =======================================================================
    // Expand / collapse
    // =======================================================================

    private fun expand(auto: Boolean) {
        if (root?.visibility != View.VISIBLE) return
        expanded = true
        if (!auto) userPinned = true
        mainHandler.removeCallbacks(autoCollapse)
        bindExpanded()
        val w = expandedW()
        val h = measureExpandedHeight(w)
        animateTo(w.toFloat(), h.toFloat(), dpF(30f), 560L, expandInterpolator)
        crossFade(true)
        if (auto && !userPinned) mainHandler.postDelayed(autoCollapse, AUTO_COLLAPSE_MS)
        ensureTicker()
    }

    private fun collapse() {
        expanded = false
        quickMode = false
        userPinned = false
        clearExpandedBackdrop()
        mainHandler.removeCallbacks(autoCollapse)
        bindCompact(currentCard())
        crossFade(false)
        animateTo(compactW().toFloat(), compactH().toFloat(), compactH() / 2f, 440L, collapseInterpolator)
    }

    private fun rescheduleAutoCollapse() {
        mainHandler.removeCallbacks(autoCollapse)
        if (expanded && !userPinned && !quickMode) {
            mainHandler.postDelayed(autoCollapse, AUTO_COLLAPSE_MS)
        }
    }

    // =======================================================================
    // Gestures: tap, swipe, long-press
    // =======================================================================

    private fun handleTouch(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                moved = false
                longFired = false
                swiped = false
                mainHandler.removeCallbacks(autoCollapse)
                mainHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90L).start()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    moved = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
                if (!swiped && moved) {
                    if (abs(dx) > swipeDistance && abs(dx) > abs(dy) * 1.2f) {
                        swiped = true
                        swipeTo(if (dx < 0f) 1 else -1)
                    } else if (abs(dy) > swipeDistance && abs(dy) > abs(dx) * 1.2f) {
                        swiped = true
                        if (dy < 0f && expanded) {
                            collapse()
                        } else if (dy > 0f && !expanded) {
                            expand(false)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                releaseCard(v)
                if (!moved && !longFired && !swiped) {
                    onTap()
                } else {
                    rescheduleAutoCollapse()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                releaseCard(v)
                rescheduleAutoCollapse()
            }
        }
        return true
    }

    private fun releaseCard(v: View) {
        v.animate().scaleX(1f).scaleY(1f).setDuration(260L)
            .setInterpolator(OvershootInterpolator(2.5f)).start()
    }

    private fun onTap() {
        if (expanded) {
            collapse()
            return
        }
        if (currentCard() == null) quickMode = true
        expand(false)
    }

    private fun onLongPress() {
        if (expanded) {
            keepOpen()
            if (quickMode && currentCard() == null) {
                collapse()
                return
            }
            quickMode = !quickMode
            bindExpanded()
            animateExpandedHeight()
        } else if (IslandPrefs.moduleOn(this, IslandPrefs.KEY_TORCH)) {
            toggleTorch(true)
        } else {
            quickMode = true
            expand(false)
        }
    }

    /** delta = +1 shows the next card (swipe left), -1 the previous one (swipe right). */
    private fun swipeTo(delta: Int) {
        val now = SystemClock.uptimeMillis()
        if (now - lastSwipeAt < 320L) return
        lastSwipeAt = now

        val list = sorted
        val wasExpanded = expanded
        val target: View = if (wasExpanded) expandedLayout else compactLayout
        val out = -delta * dpF(26f)

        target.animate().cancel()
        if (list.size < 2) {
            // Nothing to cycle to: little rubber-band wiggle
            target.animate().translationX(out * 0.35f).setStartDelay(0L).setDuration(80L)
                .setInterpolator(DecelerateInterpolator()).withEndAction {
                    target.animate().translationX(0f).setStartDelay(0L).setDuration(260L)
                        .setInterpolator(OvershootInterpolator(3f)).start()
                }.start()
            return
        }

        val idx = max(0, list.indexOfFirst { it.key == currentKey })
        val next = list[(idx + delta + list.size) % list.size]

        target.animate().translationX(out).alpha(0f).setStartDelay(0L).setDuration(110L)
            .setInterpolator(DecelerateInterpolator()).withEndAction {
                currentKey = next.key
                bindCompact(next)
                if (wasExpanded && expanded) {
                    bindExpanded()
                    animateExpandedHeight()
                }
                target.translationX = -out
                target.animate().translationX(0f).alpha(1f).setStartDelay(0L).setDuration(200L)
                    .setInterpolator(DecelerateInterpolator()).start()
            }.start()
    }

    // =======================================================================
    // IslandBus callbacks
    // =======================================================================

    override fun onIslandChanged(card: IslandCard?, popUp: Boolean, pulse: Boolean) {
        if (root == null) return
        sorted = IslandBus.all()

        if (popUp && card != null && !(expanded && quickMode)) {
            currentKey = card.key
        } else if (sorted.none { it.key == currentKey }) {
            currentKey = sorted.firstOrNull()?.key
        }

        if (pulse || popUp) glowView.pulse()

        val cur = currentCard()
        val relevant = popUp || card == null || card.key == currentKey
        if (relevant) {
            if (expanded) {
                if (cur == null && !quickMode) {
                    collapse()
                } else {
                    bindCompact(cur)
                    bindExpanded()
                    animateExpandedHeight()
                    if (popUp && !quickMode && !userPinned) rescheduleAutoCollapse()
                }
            } else {
                bindCompact(cur)
                if (popUp && card != null && cur != null) expand(true)
            }
        }
        ensureTicker()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (root == null) return
        loadPrefs()
        when (key) {
            IslandPrefs.KEY_WIDTH, IslandPrefs.KEY_HEIGHT -> {
                if (!expanded) snapCompact()
            }
            IslandPrefs.KEY_X, IslandPrefs.KEY_Y -> applyPosition()
            IslandPrefs.KEY_MEDIA, IslandPrefs.KEY_NOTIF, IslandPrefs.KEY_TIMER -> {
                IslandBus.pruneDisabled(this)
                IslandNotificationListener.instance?.resync()
            }
            IslandPrefs.KEY_CHARGING -> {
                IslandBus.pruneDisabled(this)
                refreshCharging(false)
            }
        }
    }

    // =======================================================================
    // Binding cards to views
    // =======================================================================

    private fun fresh(d: Drawable): Drawable =
        d.constantState?.newDrawable(resources)?.mutate() ?: d

    private fun loadLarge(card: IslandCard): Drawable? {
        return try {
            card.largeIcon?.loadDrawable(this)
        } catch (e: Exception) {
            null
        }
    }

    private fun applyIcon(iv: ImageView, card: IslandCard, compact: Boolean) {
        var drawable: Drawable? = null
        val art = card.art
        var bitmapUsed = false

        if (card.glyph >= 0) {
            drawable = GlyphDrawable(card.glyph, card.glyphColor)
        } else if (card.type == CardType.MEDIA && art != null) {
            iv.setImageBitmap(art)
            bitmapUsed = true
        } else {
            if (!compact) drawable = loadLarge(card)
            if (drawable == null) {
                val icon = card.appIcon
                if (icon != null) drawable = fresh(icon)
            }
        }
        if (!bitmapUsed) {
            if (drawable == null) {
                val kind = if (card.type == CardType.MEDIA) GlyphDrawable.NOTE else GlyphDrawable.BELL
                drawable = GlyphDrawable(kind, Color.WHITE)
            }
            iv.setImageDrawable(drawable)
        }

        val isGlyph = !bitmapUsed && drawable is GlyphDrawable
        iv.scaleType = if (isGlyph) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        val pad = if (isGlyph && !compact) dp(12) else 0
        iv.setPadding(pad, pad, pad, pad)
        iv.background = if (isGlyph && !compact) pillBg(0x26FFFFFF, 12f) else null
    }

    private fun clearExpandedBackdrop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            expandedLayout.setRenderEffect(null)
        }
        expandedLayout.background = null
    }

    private fun applyExpandedBackdrop(card: IslandCard?) {
        // Keep the floating Dynamic Island free of blurred/frosted backdrops.
        clearExpandedBackdrop()
    }

    private fun bindCompact(card: IslandCard?) {
        if (card == null) {
            compactIcon.visibility = View.INVISIBLE
            compactText.visibility = View.GONE
            compactEq.visibility = View.GONE
            compactEq.setPlaying(false)
            return
        }
        compactIcon.visibility = View.VISIBLE
        applyIcon(compactIcon, card, true)
        if (card.type == CardType.MEDIA) {
            compactText.visibility = View.GONE
            compactEq.visibility = View.VISIBLE
            compactEq.setPlaying(card.isPlaying)
        } else {
            compactEq.visibility = View.GONE
            compactEq.setPlaying(false)
            compactText.visibility = View.VISIBLE
            setCompactText(card)
        }
    }

    private fun setCompactText(card: IslandCard) {
        when (card.type) {
            CardType.CHARGING -> {
                compactText.text = "${card.percent}%"
                compactText.setTextColor(GREEN)
            }
            CardType.TIMER -> {
                compactText.text = timerText(card)
                compactText.setTextColor(if (card.timerDone) RED else ORANGE)
            }
            else -> {
                val b = card.badge
                compactText.text = b ?: "\u25CF"
                compactText.setTextColor(if (b != null) card.badgeColor else CYAN)
            }
        }
    }

    private fun bindExpanded() {
        val lp = expandedLayout.layoutParams
        lp.width = expandedW()
        expandedLayout.layoutParams = lp

        headerRow.visibility = View.VISIBLE
        expBar.visibility = View.GONE
        mediaControls.visibility = View.GONE
        timerControls.visibility = View.GONE
        notifControls.visibility = View.GONE
        quickPanel.visibility = View.GONE

        if (quickMode) {
            clearExpandedBackdrop()
            bindQuick()
            return
        }
        val card = currentCard()
        if (card == null) {
            clearExpandedBackdrop()
            quickMode = true
            bindQuick()
            return
        }

        applyExpandedBackdrop(card)
        applyIcon(expIcon, card, false)
        when (card.type) {
            CardType.MEDIA -> {
                expApp.text = card.appName.ifEmpty { "Now playing" }
                expTitle.text = card.title
                expTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                expSubtitle.text = card.subtitle
                expSubtitle.maxLines = 1
                mediaControls.visibility = View.VISIBLE
                btnPlay.setImageDrawable(
                    GlyphDrawable(if (card.isPlaying) GlyphDrawable.PAUSE else GlyphDrawable.PLAY, Color.BLACK)
                )
                val dur = IslandBus.mediaController?.metadata
                    ?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                if (dur > 0L) {
                    expBar.visibility = View.VISIBLE
                    expBar.setFillColor(Color.WHITE)
                    updateMediaProgress()
                }
            }
            CardType.NOTIFICATION -> {
                expApp.text = card.appName
                expTitle.text = card.title
                expTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                expSubtitle.text = card.subtitle
                expSubtitle.maxLines = 3
                if (card.progressMax > 0) {
                    expBar.visibility = View.VISIBLE
                    expBar.setFillColor(CYAN)
                    expBar.setFraction(card.progress.toFloat() / card.progressMax.toFloat())
                }
                notifControls.visibility = if (card.key == IslandBus.CARD_TORCH) View.GONE else View.VISIBLE
                btnOpen.visibility = if (card.contentIntent != null) View.VISIBLE else View.GONE
            }
            CardType.CHARGING -> {
                expApp.text = card.appName
                expTitle.text = card.title
                expTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                expSubtitle.text = card.subtitle
                expSubtitle.maxLines = 1
                expBar.visibility = View.VISIBLE
                expBar.setFillColor(GREEN)
                expBar.setFraction(card.percent / 100f)
            }
            CardType.TIMER -> {
                expApp.text = card.appName.ifEmpty { "Timer" }
                expTitle.text = timerText(card)
                expTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                expSubtitle.text = listOf(card.title, card.subtitle)
                    .filter { it.isNotBlank() }
                    .joinToString(" - ")
                expSubtitle.maxLines = 1
                timerControls.visibility = if (card.internal) View.VISIBLE else View.GONE
            }
        }
    }

    private fun bindQuick() {
        headerRow.visibility = View.GONE
        quickPanel.visibility = View.VISIBLE
        try {
            seekVolume.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (e: Exception) {
        }
        val brightness = try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (e: Exception) {
            128
        }
        seekBrightness.progress = brightness.coerceIn(0, 255)
        updateTorchUi()
    }

    private fun timerText(card: IslandCard): String {
        val now = System.currentTimeMillis()
        val secs = if (card.chronoDown) {
            max(0L, (card.chronoMs - now + 999L) / 1000L)
        } else {
            max(0L, (now - card.chronoMs) / 1000L)
        }
        val h = secs / 3600L
        val m = (secs % 3600L) / 60L
        val s = secs % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    private fun updateMediaProgress() {
        val c = IslandBus.mediaController ?: return
        val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val st = c.playbackState ?: return
        if (dur <= 0L) return
        var pos = st.position
        if (st.state == PlaybackState.STATE_PLAYING) {
            pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        expBar.setFraction(pos.coerceIn(0L, dur).toFloat() / dur.toFloat())
    }

    // =======================================================================
    // Ticker: timers, expiring cards, media progress
    // =======================================================================

    private fun needsTick(): Boolean {
        val cards = IslandBus.all()
        if (cards.any { it.expiresAt > 0L || it.type == CardType.TIMER }) return true
        return expanded && !quickMode && currentCard()?.type == CardType.MEDIA
    }

    private fun ensureTicker() {
        if (!tickerRunning && needsTick()) {
            tickerRunning = true
            mainHandler.postDelayed(ticker, 1000L)
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val expired = IslandBus.all().filter { it.expiresAt > 0L && it.expiresAt <= now }
        for (c in expired) IslandBus.remove(c.key)

        val rt = IslandBus.find(IslandBus.CARD_REST_TIMER)
        if (rt != null && !rt.timerDone && rt.chronoMs <= now) finishRestTimer(rt, now)

        refreshDynamic()
    }

    private fun finishRestTimer(card: IslandCard, now: Long) {
        card.timerDone = true
        card.subtitle = "Time's up"
        card.expiresAt = now + 6000L
        vibrate(450L)
        IslandBus.upsert(card, popUp = true, pulse = true)
    }

    private fun refreshDynamic() {
        val card = currentCard() ?: return
        when (card.type) {
            CardType.TIMER -> {
                val t = timerText(card)
                compactText.text = t
                if (expanded && !quickMode) expTitle.text = t
            }
            CardType.MEDIA -> {
                if (expanded && !quickMode) updateMediaProgress()
            }
            else -> {
            }
        }
    }

    private fun vibrate(ms: Long) {
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
        }
    }

    // =======================================================================
    // Battery / charging glow
    // =======================================================================

    private fun registerBattery() {
        val filter = IntentFilter()
        filter.addAction(Intent.ACTION_BATTERY_CHANGED)
        filter.addAction(Intent.ACTION_POWER_CONNECTED)
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED)
        val sticky: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryReceiver, filter)
        }
        if (sticky != null) handleBattery(sticky, true)
    }

    private fun handleBattery(intent: Intent, initial: Boolean) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) percent = level * 100 / scale
        batteryStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        plugType = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        setPlugged(plugType != 0, !initial)
    }

    private fun setPlugged(now: Boolean, announce: Boolean) {
        val changed = now != plugged
        plugged = now
        refreshCharging(changed && now && announce)
    }

    private fun refreshCharging(popUp: Boolean) {
        val enabled = IslandPrefs.moduleOn(this, IslandPrefs.KEY_CHARGING)
        if (enabled && plugged) {
            val card = IslandBus.find(IslandBus.CARD_CHARGING)
                ?: IslandCard(IslandBus.CARD_CHARGING, CardType.CHARGING)
            val full = batteryStatus == BatteryManager.BATTERY_STATUS_FULL || percent >= 100
            card.glyph = GlyphDrawable.BOLT
            card.glyphColor = GREEN
            card.appName = "Battery"
            card.percent = percent
            card.title = "$percent%"
            card.subtitle = when {
                full -> "Fully charged"
                plugType == BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Charging wirelessly"
                plugType == BatteryManager.BATTERY_PLUGGED_USB -> "Charging via USB"
                plugType == BatteryManager.BATTERY_PLUGGED_AC -> "Charging via AC"
                else -> "Charging"
            }
            glowView.setCharging(true, percent / 100f, popUp)
            IslandBus.upsert(card, popUp, false)
        } else {
            glowView.setCharging(false, 0f, false)
            IslandBus.remove(IslandBus.CARD_CHARGING)
        }
    }

    // =======================================================================
    // Flashlight
    // =======================================================================

    private fun setupTorch() {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cameraManager = cm
            torchId = cm.cameraIdList.firstOrNull { id ->
                val ch = cm.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            cm.registerTorchCallback(torchCallback, mainHandler)
        } catch (e: Exception) {
        }
    }

    private fun toggleTorch(showPeek: Boolean) {
        val id = torchId
        val cm = cameraManager
        if (id == null || cm == null) {
            Toast.makeText(this, "No flashlight available", Toast.LENGTH_SHORT).show()
            return
        }
        val target = !torchOn
        try {
            cm.setTorchMode(id, target)
            if (showPeek) peekTorch(target)
        } catch (e: Exception) {
            Toast.makeText(this, "Flashlight is busy", Toast.LENGTH_SHORT).show()
        }
    }

    private fun peekTorch(on: Boolean) {
        val c = IslandCard(IslandBus.CARD_TORCH, CardType.NOTIFICATION)
        c.title = "Flashlight"
        c.subtitle = if (on) "On" else "Off"
        c.appName = "Quick action"
        c.glyph = GlyphDrawable.TORCH
        c.glyphColor = if (on) YELLOW else Color.WHITE
        c.badge = if (on) "On" else "Off"
        c.badgeColor = if (on) YELLOW else Color.LTGRAY
        c.internal = true
        c.expiresAt = System.currentTimeMillis() + 2500L
        IslandBus.upsert(c, false, true)
        currentKey = c.key
        sorted = IslandBus.all()
        bindCompact(c)
        ensureTicker()
    }

    private fun updateTorchUi() {
        quickTorchIcon.setImageDrawable(
            GlyphDrawable(GlyphDrawable.TORCH, if (torchOn) YELLOW else Color.WHITE)
        )
        quickTorchText.text = if (torchOn) "Flashlight on" else "Flashlight off"
    }

    private fun applyGlassStyle() {
        if (!::islandCard.isInitialized) return
        // Keep the floating overlay solid dark instead of using glass drawables.
        islandCard.setBackgroundColor(ISLAND_BG)
    }

    private fun launchCardApp(card: IslandCard?) {
        if (card == null) return
        var launched = false
        val pi = card.contentIntent
        if (pi != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val opts = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    pi.send(this, 0, null, null, null, null, opts.toBundle())
                } else {
                    pi.send()
                }
                launched = true
            } catch (_: Exception) {
                launched = false
            }
        }
        if (!launched) {
            val pkg = card.packageName
            if (!pkg.isNullOrBlank()) {
                try {
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun openWriteSettings() {
        try {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) {
        }
    }
}

// ===========================================================================
// Spring-like interpolator (damped oscillation, overshoots then settles)
// ===========================================================================

private class SpringInterpolator(private val period: Float) : TimeInterpolator {
    override fun getInterpolation(input: Float): Float {
        val t = input.toDouble()
        val p = period.toDouble()
        return (2.0.pow(-10.0 * t) * sin((t - p / 4.0) * (2.0 * Math.PI) / p) + 1.0).toFloat()
    }
}

// ===========================================================================
// GlowView: rising liquid charging glow + ripple pulse
// ===========================================================================

class GlowView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    private val colorTop = Color.argb(170, 0, 229, 255)
    private val colorBottom = Color.argb(190, 0, 230, 118)

    private val waveA = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val waveB = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        alpha = 120
    }
    private val rippleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rippleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val pathA = Path()
    private val pathB = Path()
    private val shaderMatrix = Matrix()
    private var gradient: LinearGradient? = null

    private var charging = false
    private var level = 0f
    private var phase = 0f
    private var pulseT = 0f
    private var pulseColor = Color.WHITE

    private var waveAnim: ValueAnimator? = null
    private var levelAnim: ValueAnimator? = null
    private var pulseAnim: ValueAnimator? = null

    /** on = liquid visible; target = 0..1 fill level; rise = restart the rising animation from empty. */
    fun setCharging(on: Boolean, target: Float, rise: Boolean) {
        if (on) {
            val goal = target.coerceIn(0.18f, 1f)
            val restart = !charging || rise
            charging = true
            startWave()
            animateLevel(if (restart) 0f else level, goal, if (restart) 1500L else 600L)
        } else if (charging) {
            charging = false
            animateLevel(level, 0f, 600L)
        }
    }

    fun pulse(color: Int = Color.WHITE) {
        pulseColor = color
        pulseAnim?.cancel()
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 780L
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            pulseT = it.animatedValue as Float
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                pulseT = 0f
                invalidate()
            }
        })
        pulseAnim = a
        a.start()
    }

    private fun animateLevel(from: Float, to: Float, duration: Long) {
        levelAnim?.cancel()
        val a = ValueAnimator.ofFloat(from, to)
        a.duration = duration
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            level = it.animatedValue as Float
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (!charging && level <= 0.01f) stopWave()
            }
        })
        levelAnim = a
        a.start()
    }

    private fun startWave() {
        if (waveAnim?.isRunning == true) return
        val a = ValueAnimator.ofFloat(0f, (2.0 * Math.PI).toFloat())
        a.duration = 2600L
        a.repeatCount = ValueAnimator.INFINITE
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
        waveAnim = a
        a.start()
    }

    private fun stopWave() {
        waveAnim?.cancel()
        waveAnim = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (charging) startWave()
    }

    override fun onDetachedFromWindow() {
        waveAnim?.cancel()
        waveAnim = null
        levelAnim?.cancel()
        pulseAnim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val g = LinearGradient(0f, 0f, 0f, max(1, h).toFloat(), colorTop, colorBottom, Shader.TileMode.CLAMP)
        gradient = g
        waveA.shader = g
        waveB.shader = g
    }

    private fun buildWave(path: Path, top: Float, amp: Float, ph: Float, w: Float, h: Float) {
        path.reset()
        path.moveTo(0f, h)
        val step = max(w / 48f, 3f)
        var x = 0f
        while (x < w) {
            path.lineTo(x, top + amp * sin(x / w * 8.2f + ph))
            x += step
        }
        path.lineTo(w, top + amp * sin(8.2f + ph))
        path.lineTo(w, h)
        path.close()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (level > 0.01f) {
            val top = h * (1f - level)
            shaderMatrix.setScale(1f, max(0.01f, (h - top) / h))
            shaderMatrix.postTranslate(0f, top)
            gradient?.setLocalMatrix(shaderMatrix)

            val amp = min(h * 0.07f, 5f * resources.displayMetrics.density)
            buildWave(pathB, top, amp * 0.8f, -phase + 1.7f, w, h)
            buildWave(pathA, top, amp, phase, w, h)
            canvas.drawPath(pathB, waveB)
            canvas.drawPath(pathA, waveA)
        }

        if (pulseT > 0f && pulseT < 1f) {
            val maxR = hypot(w, h) * 0.6f
            val r = maxR * pulseT
            val fade = 1f - pulseT
            rippleFill.color = pulseColor
            rippleFill.alpha = (fade * 60f).toInt()
            rippleRing.color = pulseColor
            rippleRing.alpha = (fade * 130f).toInt()
            canvas.drawCircle(w / 2f, h / 2f, r, rippleFill)
            canvas.drawCircle(w / 2f, h / 2f, r, rippleRing)
        }
    }
}

// ===========================================================================
// EqualizerView: little animated bars for the compact media state
// ===========================================================================

class EqualizerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2EF2B0")
    }
    private val rect = RectF()
    private val bars = 4
    private var phase = 0f
    private var playing = false
    private var anim: ValueAnimator? = null

    fun setPlaying(p: Boolean) {
        if (p == playing && (anim?.isRunning == true) == p) return
        playing = p
        if (p) start() else stop()
        invalidate()
    }

    private fun start() {
        if (anim?.isRunning == true) return
        val a = ValueAnimator.ofFloat(0f, (2.0 * Math.PI).toFloat())
        a.duration = 950L
        a.repeatCount = ValueAnimator.INFINITE
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
        anim = a
        a.start()
    }

    private fun stop() {
        anim?.cancel()
        anim = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (playing) start()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val gap = w * 0.12f
        val barW = (w - gap * (bars - 1)) / bars
        for (i in 0 until bars) {
            val frac = if (playing) {
                0.3f + 0.7f * (0.5f + 0.5f * sin(phase * (1f + i * 0.45f) + i * 1.7f))
            } else {
                0.22f
            }
            val bh = max(barW, h * frac)
            val left = i * (barW + gap)
            rect.set(left, (h - bh) / 2f, left + barW, (h + bh) / 2f)
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
        }
    }
}

// ===========================================================================
// ThinBarView: slim progress bar (media position, battery, downloads)
// ===========================================================================

class ThinBarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x33FFFFFF
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val rect = RectF()
    private var fraction = 0f

    fun setFraction(f: Float) {
        fraction = f.coerceIn(0f, 1f)
        invalidate()
    }

    fun setFillColor(c: Int) {
        fill.color = c
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, track)
        if (fraction > 0f) {
            rect.set(0f, 0f, max(h, w * fraction), h)
            canvas.drawRoundRect(rect, r, r, fill)
        }
    }
}

// ===========================================================================
// GlyphDrawable: crisp vector-style icons drawn with Canvas (no resource files)
// ===========================================================================

class GlyphDrawable(private val kind: Int, tint: Int) : Drawable() {

    companion object {
        const val PLAY = 0
        const val PAUSE = 1
        const val PREV = 2
        const val NEXT = 3
        const val STOP = 4
        const val BOLT = 5
        const val TIMER = 6
        const val TORCH = 7
        const val NOTE = 8
        const val BELL = 9
        const val VOLUME = 10
        const val SUN = 11
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = tint
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = tint
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val ox = b.exactCenterX() - s / 2f
        val oy = b.exactCenterY() - s / 2f
        stroke.strokeWidth = s * 0.09f

        fun px(u: Float): Float = ox + u * s
        fun py(u: Float): Float = oy + u * s
        fun tri(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            path.reset()
            path.moveTo(px(x1), py(y1))
            path.lineTo(px(x2), py(y2))
            path.lineTo(px(x3), py(y3))
            path.close()
            canvas.drawPath(path, fill)
        }
        fun box(l: Float, t: Float, r: Float, bt: Float, rad: Float) {
            rect.set(px(l), py(t), px(r), py(bt))
            canvas.drawRoundRect(rect, rad * s, rad * s, fill)
        }

        when (kind) {
            PLAY -> tri(0.30f, 0.20f, 0.30f, 0.80f, 0.82f, 0.50f)
            PAUSE -> {
                box(0.26f, 0.20f, 0.42f, 0.80f, 0.04f)
                box(0.58f, 0.20f, 0.74f, 0.80f, 0.04f)
            }
            NEXT -> {
                tri(0.20f, 0.24f, 0.20f, 0.76f, 0.66f, 0.50f)
                box(0.70f, 0.24f, 0.80f, 0.76f, 0.03f)
            }
            PREV -> {
                tri(0.80f, 0.24f, 0.80f, 0.76f, 0.34f, 0.50f)
                box(0.20f, 0.24f, 0.30f, 0.76f, 0.03f)
            }
            STOP -> box(0.26f, 0.26f, 0.74f, 0.74f, 0.08f)
            BOLT -> {
                path.reset()
                path.moveTo(px(0.58f), py(0.05f))
                path.lineTo(px(0.25f), py(0.55f))
                path.lineTo(px(0.47f), py(0.55f))
                path.lineTo(px(0.40f), py(0.95f))
                path.lineTo(px(0.75f), py(0.42f))
                path.lineTo(px(0.53f), py(0.42f))
                path.close()
                canvas.drawPath(path, fill)
            }
            TIMER -> {
                canvas.drawCircle(px(0.5f), py(0.56f), s * 0.32f, stroke)
                canvas.drawLine(px(0.5f), py(0.56f), px(0.5f), py(0.36f), stroke)
                canvas.drawLine(px(0.5f), py(0.56f), px(0.62f), py(0.63f), stroke)
                canvas.drawLine(px(0.40f), py(0.12f), px(0.60f), py(0.12f), stroke)
            }
            TORCH -> {
                path.reset()
                path.moveTo(px(0.28f), py(0.08f))
                path.lineTo(px(0.72f), py(0.08f))
                path.lineTo(px(0.62f), py(0.30f))
                path.lineTo(px(0.38f), py(0.30f))
                path.close()
                canvas.drawPath(path, fill)
                box(0.38f, 0.32f, 0.62f, 0.92f, 0.06f)
            }
            NOTE -> {
                rect.set(px(0.20f), py(0.60f), px(0.50f), py(0.86f))
                canvas.drawOval(rect, fill)
                box(0.46f, 0.18f, 0.54f, 0.74f, 0.02f)
                path.reset()
                path.moveTo(px(0.54f), py(0.18f))
                path.lineTo(px(0.82f), py(0.30f))
                path.lineTo(px(0.82f), py(0.46f))
                path.lineTo(px(0.54f), py(0.34f))
                path.close()
                canvas.drawPath(path, fill)
            }
            BELL -> {
                path.reset()
                path.moveTo(px(0.20f), py(0.72f))
                path.cubicTo(px(0.30f), py(0.64f), px(0.30f), py(0.52f), px(0.30f), py(0.42f))
                path.cubicTo(px(0.30f), py(0.28f), px(0.40f), py(0.20f), px(0.50f), py(0.20f))
                path.cubicTo(px(0.60f), py(0.20f), px(0.70f), py(0.28f), px(0.70f), py(0.42f))
                path.cubicTo(px(0.70f), py(0.52f), px(0.70f), py(0.64f), px(0.80f), py(0.72f))
                path.close()
                canvas.drawPath(path, fill)
                canvas.drawCircle(px(0.5f), py(0.83f), s * 0.07f, fill)
            }
            VOLUME -> {
                path.reset()
                path.moveTo(px(0.14f), py(0.38f))
                path.lineTo(px(0.30f), py(0.38f))
                path.lineTo(px(0.50f), py(0.20f))
                path.lineTo(px(0.50f), py(0.80f))
                path.lineTo(px(0.30f), py(0.62f))
                path.lineTo(px(0.14f), py(0.62f))
                path.close()
                canvas.drawPath(path, fill)
                rect.set(px(0.35f), py(0.33f), px(0.69f), py(0.67f))
                canvas.drawArc(rect, -50f, 100f, false, stroke)
                rect.set(px(0.22f), py(0.20f), px(0.82f), py(0.80f))
                canvas.drawArc(rect, -50f, 100f, false, stroke)
            }
            SUN -> {
                canvas.drawCircle(px(0.5f), py(0.5f), s * 0.15f, fill)
                for (i in 0 until 8) {
                    val a = (i * Math.PI / 4.0).toFloat()
                    val c = cos(a)
                    val sn = sin(a)
                    canvas.drawLine(
                        px(0.5f + 0.26f * c), py(0.5f + 0.26f * sn),
                        px(0.5f + 0.38f * c), py(0.5f + 0.38f * sn), stroke
                    )
                }
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        stroke.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
