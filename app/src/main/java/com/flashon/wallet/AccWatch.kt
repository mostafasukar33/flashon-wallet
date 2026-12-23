package com.flashon.wallet

import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock

/**
 * Says so when Android switches «التحويل التلقائي» off by itself.
 *
 * The switch stays on until something turns it off, and that something is often not the user: closing the app by
 * force («فرض الإيقاف», or «إغلاق الكل» on some phones) makes Android take the app out of its accessibility list
 * without a word. That's what the server's log showed: "acc=1" until the app was closed, "acc=0" from the first line
 * after it started again. The iPhone then only said "the Android needs setup", and on the phone everything looked on.
 * So the app remembers that it was on, and when it finds it off it says exactly that, once: a notification here, one
 * on the iPhone, and the alert on top of the first screen with the button to fix it.
 */
object AccWatch {
    private const val NOTE = 7201
    private val main = Handler(Looper.getMainLooper())
    private val LOCK = Any()

    /**
     * Was it on before (so off now means it was lost, not "never set up"). Remembered as 1 = on, 2 = the user said
     * they don't want it. Before this version nothing was remembered: a transfer that went through means it was on.
     */
    fun was(store: Store): Boolean = when (store.getLong("acc_was")) {
        1L -> true
        2L -> false
        else -> try { val h = Xfer.history(store); (0 until h.length()).any { h.getJSONObject(it).optString("st") == "ok" } } catch (_: Exception) { false }
    }

    /** Android connected it: it works from now on, here and for the iPhone. */
    fun connected(ctx: Context) {
        val app = ctx.applicationContext
        val store = Store(app)
        store.putLong("acc_was", 1); store.putLong("acc_told", 0)
        try { app.getSystemService(NotificationManager::class.java)?.cancel(NOTE) } catch (_: Exception) { }
        MainActivity.refreshIfOpen()
        Sync.soon(app)
    }

    /** Android let go of it (switched off, or off and on again): the screens now, and the alert only if it stays off. */
    fun gone(ctx: Context) {
        MainActivity.refreshIfOpen()
        check(ctx)
    }

    /** «مش عايزه»: the user doesn't want it, so its being off isn't an alert any more. */
    fun dismiss(store: Store) { store.putLong("acc_was", 2) }

    /** Looks a little later: after the app starts Android needs some seconds to bring it back. */
    fun check(ctx: Context, after: Long = 30_000L) {
        val app = ctx.applicationContext
        main.postDelayed({ Thread { try { look(app) } catch (_: Exception) { } }.start() }, after)
    }

    /** It was on and isn't: said once, until it's on again. Blocking. */
    fun look(ctx: Context) {
        val app = ctx.applicationContext
        val store = Store(app)
        val st = Xfer.accState(app)
        if (st == "on" || st == "wait" || !was(store)) return
        // the switch is on and it isn't running: a phone that just started can take a minute or two to bring it back
        if (st == "stuck" && SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < 150_000L) { check(app, 90_000L); return }
        synchronized(LOCK) { if (store.getLong("acc_told") == 1L) return; store.putLong("acc_told", 1) }
        val stuck = st == "stuck"
        Notifier.post(app, NOTE, if (stuck) "⚠️ «التحويل التلقائي» واقف" else "⚠️ «التحويل التلقائي» اتقفل",
            if (stuck) "التحويل مش هيشتغل لحد ما تقفله وتفتحه تاني من إمكانية الوصول. افتح «محافظي» ودوس «صلّحه»."
            else "التحويل مش هيشتغل لحد ما تفتحه تاني. غالباً الأندرويد قفله لوحده علشان «محافظي» اتقفل بالقوة أو من «إغلاق الكل». افتح «محافظي» ودوس «صلّحه».", Xfer.channel(app))
        MainActivity.refreshIfOpen()
        Sync.soon(app)
        if (Xfer.remoteOn(store)) Sync.notify(app, store, listOf(Notifier.Msg(
            if (stuck) "⚠️ «التحويل التلقائي» واقف على الأندرويد" else "⚠️ «التحويل التلقائي» اتقفل على الأندرويد",
            "التحويل من الآيفون مش هيشتغل لحد ما حد يفتحه من الأندرويد: افتح «محافظي» ودوس «صلّحه».", "al-acc", group = "الأندرويد")))
    }
}
