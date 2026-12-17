package com.example.expressiveisland

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private class Slider(
        val seek: SeekBar,
        val label: TextView,
        val name: String,
        val key: String,
        val min: Int,
        val max: Int,
        val def: Int
    )

    private lateinit var prefs: SharedPreferences
    private lateinit var glassPrefs: SharedPreferences
    private lateinit var sliders: List<Slider>

    private lateinit var dotOverlay: View
    private lateinit var dotNotif: View
    private lateinit var dotWrite: View
    private lateinit var dotService: View
    private lateinit var tvOverlay: TextView
    private lateinit var tvNotif: TextView
    private lateinit var tvWrite: TextView
    private lateinit var tvService: TextView
    private lateinit var btnOverlay: Button
    private lateinit var btnNotif: Button
    private lateinit var btnWrite: Button
    private lateinit var btnService: Button

    private val colorBg = Color.parseColor("#0B0B0F")
    private val colorCard = Color.parseColor("#17171C")
    private val colorGood = Color.parseColor("#2EF2B0")
    private val colorBad = Color.parseColor("#FF5A5F")
    private val colorAccent = Color.parseColor("#2D6BFF")
    private val colorSubtle = Color.parseColor("#2A2A31")

    // =======================================================================
    // Lifecycle
    // =======================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.statusBarColor = colorBg
        window.navigationBarColor = colorBg

        prefs = IslandPrefs.prefs(this)
        glassPrefs = getSharedPreferences("island_prefs", Context.MODE_PRIVATE)

        bindViews()
        styleViews()
        setupSliders()
        setupModules()
        setupGlassToggle()
        setupButtons()

        if (savedInstanceState == null &&
            Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    override fun onResume() {
        super.onResume()

        if (Settings.canDrawOverlays(this) &&
            prefs.getBoolean(IslandPrefs.KEY_ENABLED, true) &&
            !OverlayService.isRunning
        ) {
            startIsland(false)
        }

        // After a reinstall the system can leave the listener unbound; ask it to reconnect.
        if (isListenerEnabled() && !IslandNotificationListener.connected) {
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(this, IslandNotificationListener::class.java)
                )
            } catch (e: Exception) {
            }
        }

        refreshStatus()
        // The service starts asynchronously, so refresh once more shortly afterwards.
        window.decorView.postDelayed({ refreshStatus() }, 800L)
    }

    // =======================================================================
    // View setup
    // =======================================================================

    private fun bindViews() {
        dotOverlay = findViewById(R.id.dotOverlay)
        dotNotif = findViewById(R.id.dotNotif)
        dotWrite = findViewById(R.id.dotWrite)
        dotService = findViewById(R.id.dotService)
        tvOverlay = findViewById(R.id.tvOverlay)
        tvNotif = findViewById(R.id.tvNotif)
        tvWrite = findViewById(R.id.tvWrite)
        tvService = findViewById(R.id.tvService)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnNotif = findViewById(R.id.btnNotif)
        btnWrite = findViewById(R.id.btnWrite)
        btnService = findViewById(R.id.btnService)
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(radiusDp)
        return d
    }

    private fun styleButton(b: Button, color: Int) {
        b.isAllCaps = false
        b.stateListAnimator = null
        b.background = RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), rounded(color, 12f), null)
    }

    private fun styleViews() {
        for (id in intArrayOf(R.id.cardSetup, R.id.cardCalibration, R.id.cardModules, R.id.cardTest)) {
            findViewById<View>(id).background = rounded(colorCard, 20f)
        }
        styleButton(btnOverlay, colorAccent)
        styleButton(btnNotif, colorAccent)
        styleButton(btnWrite, colorSubtle)
        styleButton(btnService, colorAccent)
        styleButton(findViewById(R.id.btnReset), colorSubtle)
        styleButton(findViewById(R.id.btnTest), colorAccent)
        styleButton(findViewById(R.id.btnTimer30), colorSubtle)
        styleButton(findViewById(R.id.btnTimer60), colorSubtle)
        styleButton(findViewById(R.id.btnTimer90), colorSubtle)
        styleButton(findViewById(R.id.btnTimer120), colorSubtle)
    }

    private fun setupSliders() {
        sliders = listOf(
            Slider(
                findViewById(R.id.seekWidth), findViewById(R.id.tvWidth),
                "Width", IslandPrefs.KEY_WIDTH, 60, 300, IslandPrefs.DEF_WIDTH
            ),
            Slider(
                findViewById(R.id.seekHeight), findViewById(R.id.tvHeight),
                "Height", IslandPrefs.KEY_HEIGHT, 20, 64, IslandPrefs.DEF_HEIGHT
            ),
            Slider(
                findViewById(R.id.seekX), findViewById(R.id.tvXOffset),
                "X offset", IslandPrefs.KEY_X, -150, 150, IslandPrefs.DEF_X
            ),
            Slider(
                findViewById(R.id.seekY), findViewById(R.id.tvYOffset),
                "Y offset", IslandPrefs.KEY_Y, 0, 80, IslandPrefs.DEF_Y
            )
        )

        for (s in sliders) {
            s.seek.max = s.max - s.min
            val saved = prefs.getInt(s.key, s.def).coerceIn(s.min, s.max)
            s.seek.progress = saved - s.min
            s.label.text = "${s.name}: $saved dp"
            s.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val value = progress + s.min
                    s.label.text = "${s.name}: $value dp"
                    if (fromUser) prefs.edit().putInt(s.key, value).apply()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                }
            })
        }

        findViewById<Button>(R.id.btnReset).setOnClickListener {
            val editor = prefs.edit()
            for (s in sliders) {
                editor.putInt(s.key, s.def)
                s.seek.progress = s.def - s.min
            }
            editor.apply()
        }
    }

    private fun bindSwitch(id: Int, key: String) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = prefs.getBoolean(key, true)
        sw.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(key, checked).apply()
        }
    }

    private fun setupModules() {
        bindSwitch(R.id.swMedia, IslandPrefs.KEY_MEDIA)
        bindSwitch(R.id.swNotifications, IslandPrefs.KEY_NOTIF)
        bindSwitch(R.id.swCharging, IslandPrefs.KEY_CHARGING)
        bindSwitch(R.id.swFlashlight, IslandPrefs.KEY_TORCH)
        bindSwitch(R.id.swTimer, IslandPrefs.KEY_TIMER)
    }

    private fun setupGlassToggle() {
        val swGlass = findViewById<Switch?>(R.id.swClearGlass) ?: return
        swGlass.isChecked = glassPrefs.getBoolean("glass_clear", false)
        swGlass.setOnCheckedChangeListener { _, isClear ->
            glassPrefs.edit().putBoolean("glass_clear", isClear).apply()
            if (OverlayService.isRunning || Settings.canDrawOverlays(this)) {
                val refreshIntent = Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH_GLASS
                }
                startService(refreshIntent)
            }
        }
    }

    private fun setupButtons() {
        btnOverlay.setOnClickListener { openOverlaySettings() }
        btnNotif.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (e: Exception) {
                toast("Could not open Notification access settings")
            }
        }
        btnWrite.setOnClickListener {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                toast("Could not open settings")
            }
        }
        btnService.setOnClickListener {
            if (OverlayService.isRunning) {
                prefs.edit().putBoolean(IslandPrefs.KEY_ENABLED, false).apply()
                stopService(Intent(this, OverlayService::class.java))
            } else {
                prefs.edit().putBoolean(IslandPrefs.KEY_ENABLED, true).apply()
                startIsland(true)
            }
            window.decorView.postDelayed({ refreshStatus() }, 600L)
        }

        findViewById<Button>(R.id.btnTest).setOnClickListener { sendTestNotification() }
        findViewById<Button>(R.id.btnTimer30).setOnClickListener { startRest(30) }
        findViewById<Button>(R.id.btnTimer60).setOnClickListener { startRest(60) }
        findViewById<Button>(R.id.btnTimer90).setOnClickListener { startRest(90) }
        findViewById<Button>(R.id.btnTimer120).setOnClickListener { startRest(120) }
    }

    // =======================================================================
    // Status
    // =======================================================================

    private fun isListenerEnabled(): Boolean {
        val cn = ComponentName(this, IslandNotificationListener::class.java)
        if (Build.VERSION.SDK_INT >= 27) {
            val nm = getSystemService(NotificationManager::class.java)
            return nm.isNotificationListenerAccessGranted(cn)
        }
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        return flat.contains(cn.flattenToString())
    }

    private fun setRow(dot: View, tv: TextView, btn: Button, ok: Boolean, title: String, onText: String, offText: String) {
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (ok) colorGood else colorBad)
        }
        tv.text = title + "\n" + (if (ok) onText else offText)
        btn.text = if (ok) "Manage" else "Grant"
    }

    private fun refreshStatus() {
        setRow(
            dotOverlay, tvOverlay, btnOverlay, Settings.canDrawOverlays(this),
            "Display over other apps", "Granted", "Not granted"
        )
        setRow(
            dotNotif, tvNotif, btnNotif, isListenerEnabled(),
            "Notification access", "Granted", "Not granted"
        )
        setRow(
            dotWrite, tvWrite, btnWrite, Settings.System.canWrite(this),
            "Brightness control (optional)", "Granted", "Not granted"
        )

        val running = OverlayService.isRunning
        dotService.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (running) colorGood else colorBad)
        }
        tvService.text = "Island overlay\n" + (if (running) "Running" else "Stopped")
        btnService.text = if (running) "Stop" else "Start"
    }

    // =======================================================================
    // Actions
    // =======================================================================

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            toast("Could not open overlay settings")
        }
    }

    private fun startIsland(interactive: Boolean): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            if (interactive) {
                toast("Grant Display over other apps first")
                openOverlaySettings()
            }
            return false
        }
        return try {
            startForegroundService(Intent(this, OverlayService::class.java))
            true
        } catch (e: Exception) {
            if (interactive) toast("Could not start the island service")
            false
        }
    }

    private fun sendTestNotification() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Grant Display over other apps first")
            openOverlaySettings()
            return
        }
        val card = IslandCard(IslandBus.CARD_TEST, CardType.NOTIFICATION)
        card.title = "Test notification"
        card.subtitle = "Your island is live. Tap to expand, swipe to switch cards, long-press for the flashlight."
        card.appName = "Expressive Island"
        card.internal = true
        card.appIcon = try {
            packageManager.getApplicationIcon(packageName)
        } catch (e: Exception) {
            null
        }
        card.contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        card.expiresAt = System.currentTimeMillis() + 60_000L

        // Posted before the service exists? The bus remembers it and pops it up on start.
        IslandBus.upsert(card, popUp = true, pulse = true)
        if (!OverlayService.isRunning) startIsland(true)
    }

    private fun startRest(seconds: Int) {
        if (!prefs.getBoolean(IslandPrefs.KEY_TIMER, true)) {
            toast("Turn on the Workout / rest timer module first")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Grant Display over other apps first")
            openOverlaySettings()
            return
        }
        IslandBus.startRestTimer(seconds)
        if (!OverlayService.isRunning) startIsland(true)
    }
}
