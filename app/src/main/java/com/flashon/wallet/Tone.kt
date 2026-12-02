package com.flashon.wallet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper

/**
 * The sounds of the notifications: money with the cashier sound (res/raw/cash.ogg, made for this app),
 * the other messages with the phone's own notification sound.
 *
 * The first messages channel ("msgs") stayed silent on the Infinix although it was at the loudest level,
 * so both channels are new (a channel's sound can't be changed by the app once it's made, only by the
 * user), with the ordinary notification sound type. And after each one the app listens: if the phone
 * played no notification sound within a second and a half (and it's on ring, not on Do Not Disturb),
 * the app plays the sound itself, so a money message is never silent.
 */
object Tone {
    const val CH_MONEY = "money"
    const val CH_MSGS = "msgs2"
    /** The old channels: "sms" and "msgs" (messages), "tx" (money, without its own sound). */
    private val OLD = listOf("sms", "msgs", "tx")

    fun cashUri(ctx: Context): Uri = Uri.parse("android.resource://" + ctx.packageName + "/" + R.raw.cash)

    private fun attrs(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** Makes the two loud channels once (and removes the old ones). */
    fun channels(ctx: Context): NotificationManager? {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return null
        try {
            if (nm.getNotificationChannel(CH_MONEY) == null) {
                nm.createNotificationChannel(NotificationChannel(CH_MONEY, "💰 الفلوس", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "كل فلوس داخلة أو خارجة، بصوت الكاشير"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 200, 120, 200)
                    enableLights(true)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setSound(cashUri(ctx), attrs())
                })
            }
            if (nm.getNotificationChannel(CH_MSGS) == null) {
                nm.createNotificationChannel(NotificationChannel(CH_MSGS, "💬 الرسايل", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "كل رسالة بتوصل الموبايل، بصوت الإشعارات بتاع الموبايل"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 250, 150, 250)
                    enableLights(true)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setSound(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI, attrs())
                })
            }
            for (old in OLD) if (nm.getNotificationChannel(old) != null) try { nm.deleteNotificationChannel(old) } catch (_: Exception) { }
        } catch (_: Exception) { }
        return nm
    }

    /** How loud a channel is (4 = with sound and pop-up, 0 = off, -1 = not made yet). */
    fun level(ctx: Context, ch: String): Int = try {
        val nm = channels(ctx)
        if (nm == null) -1 else if (!nm.areNotificationsEnabled()) 0 else (nm.getNotificationChannel(ch)?.importance ?: -1)
    } catch (_: Exception) { -1 }

    /** For the server log: how many times the phone played the sound itself, and how many times the app had to. */
    @Volatile var bySystem = 0
    @Volatile var byApp = 0
    fun diag(ctx: Context): String {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val am = ctx.getSystemService(AudioManager::class.java)
        fun snd(ch: String) = try { if (nm?.getNotificationChannel(ch)?.sound != null) 1 else 0 } catch (_: Exception) { -1 }
        return ";tone=" + bySystem + "/" + byApp + ";chs=" + level(ctx, CH_MONEY) + snd(CH_MONEY) + "," + level(ctx, CH_MSGS) + snd(CH_MSGS) +
            ";ring=" + (try { am?.ringerMode ?: -1 } catch (_: Exception) { -1 }) +
            ";dnd=" + (try { nm?.currentInterruptionFilter ?: -1 } catch (_: Exception) { -1 }) +
            ";nvol=" + (try { am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: -1 } catch (_: Exception) { -1 })
    }

    /** Usages a notification sound plays with (the phone's own, or one an OEM picks instead). */
    private val LOUD = setOf(
        AudioAttributes.USAGE_NOTIFICATION, AudioAttributes.USAGE_NOTIFICATION_RINGTONE, 7, 8, 9,
        AudioAttributes.USAGE_NOTIFICATION_EVENT, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
    )

    /** Is this player playing now. Android hides isActive() from apps, so it's opened with HiddenApiBypass
     *  (already used in [Quiet]); if that fails it says null (unknown). */
    @Volatile private var isActive: java.lang.reflect.Method? = null
    @Volatile private var triedActive = false
    private fun active(c: AudioPlaybackConfiguration): Boolean? {
        if (!triedActive) {
            triedActive = true
            try {
                if (android.os.Build.VERSION.SDK_INT >= 28) org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/media/AudioPlaybackConfiguration;")
                isActive = AudioPlaybackConfiguration::class.java.getMethod("isActive")
            } catch (_: Throwable) { isActive = null }
        }
        val m = isActive ?: return null
        return try { m.invoke(c) as? Boolean } catch (_: Throwable) { null }
    }

    private fun loudOnes(list: List<AudioPlaybackConfiguration>?): List<AudioPlaybackConfiguration> =
        list?.filter { c -> try { c.audioAttributes.usage in LOUD } catch (_: Exception) { false } } ?: emptyList()

    /**
     * A notification sound started: a player with a notification usage that wasn't there before [before]
     * (the phone makes a new one for each notification sound) and is playing (or can't be told: taken as yes),
     * or one that was there and is playing now.
     */
    private fun started(list: List<AudioPlaybackConfiguration>?, before: Set<AudioPlaybackConfiguration>) =
        loudOnes(list).any { c -> val a = active(c); if (c in before) a == true else a != false }

    /** A ringtone playing now is kept here, so it isn't stopped half way when nothing else holds it. */
    @Volatile private var playing: Ringtone? = null

    /**
     * Shows [n] on [ch] and makes sure it's heard (see the top). Returns at once: the listening goes on
     * in the background for 1.5 seconds.
     */
    fun post(ctx: Context, nm: NotificationManager, id: Int, n: Notification, ch: String) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AudioManager::class.java)
        val channel = try { nm.getNotificationChannel(ch) } catch (_: Exception) { null }
        // the user turned it down to silent on purpose, or the phone is on vibrate/silent/Do Not Disturb: nothing to add
        val want = am != null && channel != null && nm.areNotificationsEnabled() &&
            channel.importance >= NotificationManager.IMPORTANCE_DEFAULT &&
            am.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
            nm.currentInterruptionFilter <= NotificationManager.INTERRUPTION_FILTER_ALL &&
            am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0
        if (!want) { nm.notify(id, n); return }
        val now = try { am!!.activePlaybackConfigurations } catch (_: Exception) { null }
        // players already playing a notification sound (another app's) count as nothing new
        val before = loudOnes(now).filter { active(it) != true }.toHashSet()
        val playingBefore = loudOnes(now).filter { active(it) == true }.toHashSet()
        val heard = java.util.concurrent.atomic.AtomicBoolean(false)
        fun check(list: List<AudioPlaybackConfiguration>?) { if (started(list?.filter { it !in playingBefore }, before)) heard.set(true) }
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) { check(configs) }
        }
        val main = Handler(Looper.getMainLooper())
        try { am!!.registerAudioPlaybackCallback(cb, main) } catch (_: Exception) { }
        nm.notify(id, n)
        val sound = channel!!.sound ?: (if (ch == CH_MONEY) cashUri(app) else android.provider.Settings.System.DEFAULT_NOTIFICATION_URI)
        Thread {
            try {
                val end = System.currentTimeMillis() + 1500
                while (!heard.get() && System.currentTimeMillis() < end) {
                    Thread.sleep(100)
                    check(try { am!!.activePlaybackConfigurations } catch (_: Exception) { null })
                }
            } catch (_: Exception) { }
            main.post { try { am!!.unregisterAudioPlaybackCallback(cb) } catch (_: Exception) { } }
            if (heard.get()) { bySystem++; return@Thread }
            byApp++
            play(app, sound)
        }.start()
    }

    /** Plays [uri] once as a notification sound (quiet on vibrate/silent like any notification). */
    fun play(ctx: Context, uri: Uri) {
        try {
            val r = RingtoneManager.getRingtone(ctx, uri) ?: RingtoneManager.getRingtone(ctx, cashUri(ctx)) ?: return
            r.audioAttributes = attrs()
            playing?.let { try { it.stop() } catch (_: Exception) { } }
            playing = r
            r.play()
            Handler(Looper.getMainLooper()).postDelayed({ if (playing === r) playing = null }, 4000)
        } catch (_: Exception) { }
    }
}
