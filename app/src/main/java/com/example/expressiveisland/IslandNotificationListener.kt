package com.example.expressiveisland

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

// ---------------------------------------------------------------------------
// Shared model: cards shown by the island
// ---------------------------------------------------------------------------

enum class CardType(val priority: Int) {
    TIMER(0),
    MEDIA(1),
    CHARGING(2),
    NOTIFICATION(3)
}

class IslandCard(val key: String, val type: CardType) {
    var title: String = ""
    var subtitle: String = ""
    var appName: String = ""
    var packageName: String? = null

    /** Short text shown on the right side of the collapsed pill (overrides the default). */
    var badge: String? = null
    var badgeColor: Int = Color.WHITE

    /** If >= 0, a GlyphDrawable kind is drawn instead of an app icon. */
    var glyph: Int = -1
    var glyphColor: Int = Color.WHITE

    var appIcon: Drawable? = null
    var largeIcon: Icon? = null
    var art: Bitmap? = null

    // media
    var isPlaying: Boolean = false

    // charging
    var percent: Int = 0

    // timers (wall-clock milliseconds)
    var chronoMs: Long = 0L
    var chronoDown: Boolean = false
    var timerDone: Boolean = false

    // notifications
    var ongoing: Boolean = false
    var sbnKey: String? = null
    var contentIntent: PendingIntent? = null
    var progress: Int = 0
    var progressMax: Int = 0

    /** Cards created by this app itself (test card, rest timer, flashlight toast). */
    var internal: Boolean = false

    var postedAt: Long = System.currentTimeMillis()

    /** Wall-clock time after which the card is removed automatically (0 = never). */
    var expiresAt: Long = 0L
}

// ---------------------------------------------------------------------------
// Preferences shared by MainActivity, OverlayService and the listener
// ---------------------------------------------------------------------------

object IslandPrefs {
    private const val FILE = "expressive_island_prefs"

    const val KEY_WIDTH = "width_dp"
    const val KEY_HEIGHT = "height_dp"
    const val KEY_X = "x_offset_dp"
    const val KEY_Y = "y_offset_dp"

    const val KEY_MEDIA = "module_media"
    const val KEY_NOTIF = "module_notifications"
    const val KEY_CHARGING = "module_charging"
    const val KEY_TORCH = "module_flashlight"
    const val KEY_TIMER = "module_timer"

    const val KEY_ENABLED = "island_enabled"

    const val DEF_WIDTH = 118
    const val DEF_HEIGHT = 34
    const val DEF_X = 0
    const val DEF_Y = 8

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun moduleOn(ctx: Context, key: String): Boolean = prefs(ctx).getBoolean(key, true)

    fun intVal(ctx: Context, key: String, def: Int): Int = prefs(ctx).getInt(key, def)
}

// ---------------------------------------------------------------------------
// In-process event bus (everything runs on the main thread)
// ---------------------------------------------------------------------------

object IslandBus {
    const val CARD_MEDIA = "media"
    const val CARD_CHARGING = "charging"
    const val CARD_REST_TIMER = "rest_timer"
    const val CARD_TORCH = "torch_toast"
    const val CARD_TEST = "test_notification"

    interface Listener {
        /**
         * card    = the card that changed (null when one was removed)
         * popUp   = briefly expand the island to show this card
         * pulse   = play the ripple pulse
         */
        fun onIslandChanged(card: IslandCard?, popUp: Boolean, pulse: Boolean)
    }

    private val cards = LinkedHashMap<String, IslandCard>()
    private val listeners = ArrayList<Listener>()
    private var pendingPopUp: String? = null

    /** Active media session controller, used by the island's transport buttons. */
    var mediaController: MediaController? = null

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun find(key: String): IslandCard? = cards[key]

    fun hasCards(): Boolean = cards.isNotEmpty()

    fun all(): List<IslandCard> =
        cards.values.sortedWith(compareBy<IslandCard>({ it.type.priority }, { -it.postedAt }))

    fun upsert(card: IslandCard, popUp: Boolean = false, pulse: Boolean = false) {
        cards[card.key] = card
        if (popUp && listeners.isEmpty()) pendingPopUp = card.key
        dispatch(card, popUp, pulse)
    }

    fun remove(key: String) {
        if (cards.remove(key) != null) dispatch(null, false, false)
    }

    fun removeWhere(predicate: (IslandCard) -> Boolean) {
        val iter = cards.values.iterator()
        var removed = false
        while (iter.hasNext()) {
            if (predicate(iter.next())) {
                iter.remove()
                removed = true
            }
        }
        if (removed) dispatch(null, false, false)
    }

    /** Drops cards whose module has been switched off in settings. */
    fun pruneDisabled(ctx: Context) {
        removeWhere { c ->
            when (c.type) {
                CardType.MEDIA -> !IslandPrefs.moduleOn(ctx, IslandPrefs.KEY_MEDIA)
                CardType.NOTIFICATION -> !c.internal && !IslandPrefs.moduleOn(ctx, IslandPrefs.KEY_NOTIF)
                CardType.CHARGING -> !IslandPrefs.moduleOn(ctx, IslandPrefs.KEY_CHARGING)
                CardType.TIMER -> !IslandPrefs.moduleOn(ctx, IslandPrefs.KEY_TIMER)
            }
        }
    }

    /** A card posted while the overlay service was not running yet is popped up once it starts. */
    fun consumePendingPopUp(): String? {
        val k = pendingPopUp
        pendingPopUp = null
        return k
    }

    // ---- built-in rest timer -------------------------------------------------

    fun startRestTimer(seconds: Int) {
        val now = System.currentTimeMillis()
        val card = cards[CARD_REST_TIMER] ?: IslandCard(CARD_REST_TIMER, CardType.TIMER)
        card.title = "Rest timer"
        card.subtitle = ""
        card.appName = "Workout"
        card.glyph = GlyphDrawable.TIMER
        card.glyphColor = Color.parseColor("#FFB020")
        card.internal = true
        card.chronoDown = true
        card.chronoMs = now + seconds * 1000L
        card.timerDone = false
        card.expiresAt = 0L
        card.postedAt = now
        upsert(card, popUp = true, pulse = true)
    }

    fun addRestSeconds(seconds: Int) {
        val card = cards[CARD_REST_TIMER] ?: return
        val now = System.currentTimeMillis()
        val base = if (card.timerDone || card.chronoMs < now) now else card.chronoMs
        card.chronoMs = base + seconds * 1000L
        card.timerDone = false
        card.subtitle = ""
        card.expiresAt = 0L
        upsert(card, popUp = false, pulse = true)
    }

    private fun dispatch(card: IslandCard?, popUp: Boolean, pulse: Boolean) {
        for (l in ArrayList(listeners)) l.onIslandChanged(card, popUp, pulse)
    }
}

// ---------------------------------------------------------------------------
// NotificationListenerService: notifications, media sessions, timers, navigation
// ---------------------------------------------------------------------------

class IslandNotificationListener : NotificationListenerService() {

    companion object {
        var instance: IslandNotificationListener? = null
        var connected: Boolean = false
        private const val NOTIFICATION_LIFETIME_MS = 45_000L
    }

    private var sessionManager: MediaSessionManager? = null
    private var tracked: List<MediaController> = emptyList()

    private val listenerComponent: ComponentName by lazy {
        ComponentName(this, IslandNotificationListener::class.java)
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            setControllers(controllers)
        }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            updateMedia()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            updateMedia()
        }

        override fun onSessionDestroyed() {
            updateMedia()
        }
    }

    // ---- lifecycle -----------------------------------------------------------

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        connected = true
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            sessionManager = msm
            msm.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent)
            setControllers(msm.getActiveSessions(listenerComponent))
        } catch (e: SecurityException) {
            // Notification access was revoked while connecting; nothing to do.
        }
        scanActive()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        teardown()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        connected = false
        if (instance === this) instance = null
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (e: Exception) {
        }
        for (c in tracked) {
            try {
                c.unregisterCallback(mediaCallback)
            } catch (e: Exception) {
            }
        }
        tracked = emptyList()
        IslandBus.mediaController = null
        IslandBus.removeWhere { it.type == CardType.MEDIA || it.sbnKey != null }
    }

    /** Re-evaluates media and active notifications (called when modules are toggled). */
    fun resync() {
        IslandBus.pruneDisabled(this)
        updateMedia()
        scanActive()
    }

    // ---- notifications -------------------------------------------------------

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handlePosted(sbn, true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) IslandBus.remove("n:" + sbn.key)
    }

    private fun scanActive() {
        try {
            val list = activeNotifications ?: return
            for (sbn in list) handlePosted(sbn, false)
        } catch (e: Exception) {
        }
    }

    private fun handlePosted(sbn: StatusBarNotification, live: Boolean) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        val extras = n.extras ?: return

        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        // Media notifications are handled through the media session instead.
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return

        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val category = n.category ?: ""
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
        if (title.isBlank() && body.isBlank()) return

        val hasChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val isTimer = ongoing && (hasChronometer || category == "stopwatch")
        val isNav = ongoing && category == "navigation"

        if (isTimer) {
            if (!IslandPrefs.moduleOn(this, IslandPrefs.KEY_TIMER)) return
        } else if (ongoing && !isNav) {
            return // ignore other persistent/system notifications
        } else if (!IslandPrefs.moduleOn(this, IslandPrefs.KEY_NOTIF)) {
            return
        }

        val key = "n:" + sbn.key
        val existing = IslandBus.find(key)
        val card = existing ?: IslandCard(key, if (isTimer) CardType.TIMER else CardType.NOTIFICATION)
        val textChanged = existing == null || body != card.subtitle

        card.sbnKey = sbn.key
        card.packageName = sbn.packageName
        card.appName = labelFor(sbn.packageName)
        card.title = if (title.isBlank()) card.appName else title
        card.subtitle = body
        if (card.appIcon == null) card.appIcon = iconFor(sbn.packageName)
        card.largeIcon = n.getLargeIcon()
        card.contentIntent = n.contentIntent
        card.ongoing = ongoing
        card.postedAt = sbn.postTime
        card.expiresAt = if (ongoing) 0L else System.currentTimeMillis() + NOTIFICATION_LIFETIME_MS

        if (isTimer) {
            val whenMs = n.`when`
            card.chronoMs = if (whenMs > 0L) whenMs else System.currentTimeMillis()
            card.chronoDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        } else {
            val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            card.progressMax = if (indeterminate) 0 else max
            card.progress = extras.getInt(Notification.EXTRA_PROGRESS, 0)
        }

        val onlyOnce = (n.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0
        val popUp = live && (existing == null || (textChanged && !onlyOnce && !ongoing))
        IslandBus.upsert(card, popUp, false)
    }

    private fun labelFor(pkg: String): String {
        return try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg.substringAfterLast('.')
        }
    }

    private fun iconFor(pkg: String): Drawable? {
        return try {
            packageManager.getApplicationIcon(pkg)
        } catch (e: Exception) {
            null
        }
    }

    // ---- media sessions ------------------------------------------------------

    private fun setControllers(list: List<MediaController>?) {
        for (c in tracked) {
            try {
                c.unregisterCallback(mediaCallback)
            } catch (e: Exception) {
            }
        }
        tracked = list?.toList() ?: emptyList()
        for (c in tracked) {
            try {
                c.registerCallback(mediaCallback)
            } catch (e: Exception) {
            }
        }
        updateMedia()
    }

    private fun pickController(): MediaController? {
        return tracked.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: tracked.firstOrNull {
                it.metadata != null && it.playbackState?.state == PlaybackState.STATE_PAUSED
            }
            ?: tracked.firstOrNull { it.metadata != null }
    }

    private fun dropMedia() {
        IslandBus.mediaController = null
        IslandBus.remove(IslandBus.CARD_MEDIA)
    }

    private fun updateMedia() {
        if (!IslandPrefs.moduleOn(this, IslandPrefs.KEY_MEDIA)) {
            dropMedia()
            return
        }
        val c = pickController()
        val md = c?.metadata
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        if (c == null || title.isBlank()) {
            dropMedia()
            return
        }
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val art = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val playing = c.playbackState?.state == PlaybackState.STATE_PLAYING

        val existing = IslandBus.find(IslandBus.CARD_MEDIA)
        val card = existing ?: IslandCard(IslandBus.CARD_MEDIA, CardType.MEDIA)
        val titleChanged = existing == null || existing.title != title
        val stateChanged = existing != null && existing.isPlaying != playing

        card.packageName = c.packageName
        card.title = title
        card.subtitle = artist
        card.art = art
        card.isPlaying = playing
        card.appName = labelFor(c.packageName)
        if (card.appIcon == null || titleChanged) card.appIcon = iconFor(c.packageName)

        IslandBus.mediaController = c
        IslandBus.upsert(card, popUp = playing && titleChanged, pulse = stateChanged)
    }
}
