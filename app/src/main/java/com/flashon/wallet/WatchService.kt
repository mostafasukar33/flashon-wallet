package com.flashon.wallet

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.provider.Telephony
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the app awake so a wallet SMS reaches the other phone the moment it lands, even when the
 * app is closed and swiped away. Phones like Infinix, Tecno, Xiaomi and Oppo don't wake a closed
 * app for an SMS, so the manifest receiver alone never ran there. A foreground service (with its
 * small fixed notification, which Android requires) is not killed, and while it lives it catches
 * every SMS twice over: its own SMS receiver, and a watcher on the inbox itself.
 */
class WatchService : Service() {
    companion object {
        // "watch" was MIN, "watch2" LOW (XOS tucked it away as silent): this one shows at the top, with no sound
        const val CH = "watch3"
        const val NOTE_ID = 7001
        /** How late the last minute tick came, and the worst since this process started (ms), for the server log. */
        @Volatile var tickLate = 0L
        @Volatile var tickLateMax = 0L
        @Volatile var running = false
            private set
        @Volatile var bornAt = 0L   // when this process started the watcher (0 = not in this process)
        /** Last time each way caught something (any SMS) and how many times, for the server log only. */
        @Volatile var seen = HashMap<String, Long>()
        @Volatile var counts = HashMap<String, Int>()
        @Synchronized fun saw(way: String) {
            seen = HashMap(seen).also { it[way] = System.currentTimeMillis() }
            counts = HashMap(counts).also { it[way] = (it[way] ?: 0) + 1 }
        }

        /** Starts the watcher if SMS reading is allowed. Safe to call any time, from anywhere. */
        fun start(ctx: Context) {
            if (!SmsSource.hasPermission(ctx)) return
            val app = ctx.applicationContext
            try { app.startForegroundService(Intent(app, WatchService::class.java)) } catch (_: Exception) { }
            WatchJob.schedule(app)
        }
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var receiver: BroadcastReceiver? = null
    private var observer: ContentObserver? = null
    private var statusStop: (() -> Unit)? = null
    /** On its own thread: a send that waits for the internet must not hold the SMS receiver, which lives on [handler]. */
    private val reader = Executors.newSingleThreadExecutor()
    private val reading = AtomicBoolean(false)
    private val scan = Runnable {
        if (reading.compareAndSet(false, true)) try {
            reader.execute { reading.set(false); try { SmsSource.catchUp(this, "box") } catch (_: Exception) { } }
        } catch (_: Exception) { reading.set(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTE_ID, note())
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        running = true
        if (bornAt == 0L) {
            bornAt = System.currentTimeMillis()
            AccWatch.check(this)   // the app was closed by force: Android switches «التحويل التلقائي» off with it
            val app = applicationContext
            Thread { try { Xfer.recover(app) } catch (_: Exception) { } }.start()   // …and a transfer may have been on its way
        }
        try { Freeze.beat(this) } catch (_: Exception) { }   // a long silence before this start = the phone held the app
        if (thread == null) watch()
        TickReceiver.next(this)
        try { Remote.keep(this) } catch (_: Exception) { }   // the line the iPhone's transfer requests come on (when turned on)
        NoteListener.rebind(this)
        handler?.post(scan)   // anything that came while the watcher was stopped
        return START_STICKY
    }

    private fun note(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            for (old in listOf("watch", "watch2")) try { nm.deleteNotificationChannel(old) } catch (_: Exception) { }
            nm.createNotificationChannel(NotificationChannel(CH, "محافظي شغال", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "علشان التحويلات توصل الموبايل التاني في نفس اللحظة"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
        }
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(0xFF1E5AA8.toInt())
            .setContentTitle("💰 محافظي شغال ومستني التحويلات")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setShowWhen(false)
            .build()
    }

    private fun watch() {
        val t = HandlerThread("watch").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        // 1) the SMS itself, the moment it lands (works while this service lives, on any phone)
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                saw("watch")
                val ins = SmsReceiver.wallet(SmsReceiver.split(context, intent))
                if (ins.isEmpty()) return
                // goAsync keeps the phone awake until the send is done (a plain post let it fall asleep first)
                val pending = goAsync()
                Thread { try { SmsSource.deliver(context, ins.map { it.raw() }, "watch", SmsReceiver.lagOf(ins)) } catch (_: Exception) { } finally { pending.finish() } }.start()
            }
        }
        val f = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply { priority = 999 }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, android.Manifest.permission.BROADCAST_SMS, h, Context.RECEIVER_EXPORTED)
            else registerReceiver(r, f, android.Manifest.permission.BROADCAST_SMS, h)
            receiver = r
        } catch (_: Exception) { }
        // 2) the inbox: catches it too if the SMS broadcast never came (a second later, once it is saved)
        val o = object : ContentObserver(h) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                saw("box")
                SmsSource.awake(this@WatchService, "box", 10_000L)   // stay awake for the short wait below
                h.removeCallbacks(scan); h.postDelayed(scan, 1500)
            }
        }
        try { contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, o); observer = o } catch (_: Exception) { }
        // 3) «حالة الأندرويد» and the alerts on the iPhone: battery, charger, each line's network, missed calls
        statusStop = try { Status.watch(this, h) } catch (_: Exception) { null }
    }

    /** Swiped away from the recent apps: come back by itself a second later. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val pi = PendingIntent.getForegroundService(this, 2, Intent(this, WatchService::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            getSystemService(AlarmManager::class.java).set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1000, pi)
        } catch (_: Exception) { }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        try { receiver?.let { unregisterReceiver(it) } } catch (_: Exception) { }
        try { observer?.let { contentResolver.unregisterContentObserver(it) } } catch (_: Exception) { }
        try { statusStop?.invoke() } catch (_: Exception) { }
        thread?.quitSafely()
        reader.shutdown()
        thread = null; handler = null; receiver = null; observer = null; statusStop = null
        super.onDestroy()
    }
}

/** A safety net if the phone stopped the watcher anyway: every 15 minutes (Android's shortest) it reads what came and starts the watcher again. */
class WatchJob : JobService() {
    companion object {
        private const val JOB = 42
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(JOB) != null) return
            try {
                js.schedule(JobInfo.Builder(JOB, ComponentName(ctx, WatchJob::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build())
            } catch (_: Exception) { }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try { SmsSource.catchUp(this, "job") } catch (_: Exception) { }
            if (!WatchService.running) WatchService.start(this)
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}

/**
 * Every minute, an alarm-clock alarm that wakes the phone even in deep sleep. Another developer found
 * XOS still delivers that kind to an app it froze; an ordinary exact alarm was held 18 minutes here: reads the last wallet messages
 * and sends what's new. On phones that hold back the SMS broadcast from apps in the background
 * (Infinix on Android 16 did: nothing came until the app was opened), this is what still gets it out.
 */
class TickReceiver : BroadcastReceiver() {
    companion object {
        private const val EVERY = 60_000L
        fun next(ctx: Context) {
            val app = ctx.applicationContext
            val am = app.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(app, 3, Intent(app, TickReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // محافظي is the SMS app, or has notification access: every SMS reaches it anyway, so no ⏰ every minute
            // (it didn't get past the freeze either)
            if (SmsApp.isDefault(app) || NoteListener.granted(app)) { try { am.cancel(pi) } catch (_: Exception) { }; return }
            val at = System.currentTimeMillis() + EVERY
            Store(app).putLong("tick_at", at)
            try {
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                    // an "alarm clock" alarm: reported to still reach an app XOS froze (a plain exact one waited 18 minutes)
                    val show = PendingIntent.getActivity(app, 4, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
                } else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } catch (_: Exception) {
                try { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) } catch (_: Exception) {
                    try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) } catch (_: Exception) { } }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        WatchService.saw("tick")
        val due = Store(context).getLong("tick_at")
        if (due > 0) {
            val late = (System.currentTimeMillis() - due).coerceAtLeast(0)
            WatchService.tickLate = late
            if (late > WatchService.tickLateMax) WatchService.tickLateMax = late
        }
        next(context)
        try { Freeze.beat(context) } catch (_: Exception) { }
        try { Remote.keep(context) } catch (_: Exception) { }
        val pending = goAsync()
        Thread {
            try { SmsSource.catchUp(context, "tick") } catch (_: Exception) { } finally { pending.finish() }
        }.start()
        if (!WatchService.running) WatchService.start(context)
    }
}
