package com.flashon.wallet

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.CallLog
import android.provider.Settings
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * «حالة الأندرويد» on the iPhone, for someone who leaves the Android at home: the battery and the charger, each
 * line's network, Wi-Fi or data. Sent every few minutes (with [Beat]) and when something changes, locked with
 * the link's key like everything else. And alerts on the iPhone when something needs a hand:
 *  - the battery is down to 20% (then 10%) and it isn't charging; the charger came out (and back in);
 *  - a line has had no network for 5 minutes (and when it's back);
 *  - the phone went quiet for 15 minutes: the phone can't say that itself, so with each state it leaves the server
 *    that notification, locked now, and the server sends it if it hears nothing (and the phone says when it's back).
 */
object Status {
    fun enabled(store: Store) = Sync.isOn(store)

    private val io = Executors.newSingleThreadExecutor()
    private val ht = HandlerThread("status").also { it.start() }
    private val later = Handler(ht.looper)
    @Volatile private var lastSent = 0L
    @Volatile private var lastSig = ""

    private const val SEND_GAP = 60_000L
    private const val UNPLUG_WAIT = 20_000L        // a loose cable isn't "the charger came out"
    private const val NO_SIGNAL = 5 * 60_000L

    // ---------- what the phone looks like now ----------

    class Bat(val level: Int, val plugged: Int, val full: Boolean)

    fun battery(ctx: Context): Bat? {
        val i = try { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null } ?: return null
        val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return Bat(if (l >= 0 && s > 0) l * 100 / s else -1, i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
            i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_FULL)
    }

    private fun plugName(p: Int) = when (p) {
        BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wl"; 0 -> ""; else -> "dock"
    }

    fun net(ctx: Context): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val c = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            c == null -> "none"
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "data"
            c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
    } catch (_: Exception) { "" }

    private fun phonePerm(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    class Sim(val slot: Int, val sub: Int, val name: String, val st: Int, val lvl: Int)

    /** Each SIM in the phone, line 1 first: its network (0 = on, 1 = none, 2 = emergency calls only, 3 = off) and bars (0-4). */
    fun sims(ctx: Context): List<Sim> {
        if (!phonePerm(ctx)) return emptyList()
        val sm = ctx.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        val list = try { sm.activeSubscriptionInfoList } catch (_: Exception) { null } ?: return emptyList()
        return list.sortedBy { it.simSlotIndex }.map { info ->
            val t = try { tm.createForSubscriptionId(info.subscriptionId) } catch (_: Exception) { tm }
            val ss = try {
                if (Build.VERSION.SDK_INT >= 33) t.getServiceState(TelephonyManager.INCLUDE_LOCATION_DATA_NONE) else t.serviceState
            } catch (_: Exception) { null }
            val lvl = try { if (Build.VERSION.SDK_INT >= 28) t.signalStrength?.level ?: -1 else -1 } catch (_: Exception) { -1 }
            Sim(info.simSlotIndex + 1, info.subscriptionId, (info.carrierName ?: info.displayName ?: "").toString().take(24), ss?.state ?: -1, lvl)
        }
    }

    /** How many SIMs are in the phone (line names only matter with two). */
    fun lineCount(ctx: Context): Int = try {
        if (!phonePerm(ctx)) SmsApp.subs(ctx).size else ctx.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoCount ?: 1
    } catch (_: Exception) { 1 }

    /** Line 1 / line 2 for a SIM id (its slot), or null. */
    fun lineOf(ctx: Context, sub: Int): Int? {
        if (sub < 0) return null
        return try { if (Build.VERSION.SDK_INT >= 29) SubscriptionManager.getSlotIndex(sub).takeIf { it >= 0 }?.plus(1) else null } catch (_: Exception) { null }
    }

    private fun airplane(ctx: Context) = try { Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 } catch (_: Exception) { false }

    /** The state the iPhone shows (no numbers, no messages). */
    fun json(ctx: Context): JSONObject {
        val b = battery(ctx)
        val o = JSONObject().put("t", System.currentTimeMillis())
            .put("bat", b?.level ?: -1).put("chg", plugName(b?.plugged ?: 0)).put("full", b?.full == true)
            .put("net", net(ctx)).put("air", airplane(ctx)).put("perm", phonePerm(ctx))
            .put("v", Updater.currentCode(ctx))
        o.put("sims", JSONArray().apply { for (s in sims(ctx)) put(JSONObject().put("slot", s.slot).put("name", s.name).put("st", s.st).put("lvl", s.lvl)) })
        return o
    }

    // ---------- words ----------

    fun clock(t: Long): String {
        val d = Date(t)
        val h = SimpleDateFormat("H", Locale.US).format(d).toInt()
        return SimpleDateFormat("h:mm", Locale.US).format(d) + (if (h < 12) " ص" else " م")
    }

    fun dur(ms: Long): String {
        val m = (ms / 60_000L).coerceAtLeast(1)
        if (m < 60) return when (m) { 1L -> "دقيقة"; 2L -> "دقيقتين"; in 3..10 -> "$m دقايق"; else -> "$m دقيقة" }
        val h = m / 60
        val rest = m % 60
        val hs = when (h) { 1L -> "ساعة"; 2L -> "ساعتين"; in 3..10 -> "$h ساعات"; else -> "$h ساعة" }
        return if (rest >= 5 && h < 3) "$hs و${dur(rest * 60_000L)}" else hs
    }

    private fun batText(b: Bat?) = if (b == null || b.level < 0) "" else "البطارية ${b.level}%" + (if (b.plugged != 0) " ⚡" else "")

    // ---------- the alerts ----------

    /** Looks at the battery, the charger and each line, and tells the iPhone what needs a hand. Blocking. */
    @Synchronized fun check(ctx: Context) {
        val store = Store(ctx)
        if (!enabled(store)) return
        val p = Relay.prefs(store)
        val now = System.currentTimeMillis()
        val out = ArrayList<Notifier.Msg>()
        val b = battery(ctx)
        if (b != null && b.level >= 0) {
            val plugged = b.plugged != 0
            val was = store.getLong("st_plug")   // 0 = don't know yet, 1 = on the charger, 2 = not
            if (plugged) {
                if (store.getLong("st_chgsent") > 0 && p.chg) out += Notifier.Msg("⚡ الأندرويد اتحط على الشاحن", batText(b), "al-chg", group = "الأندرويد")
                store.putLong("st_chgsent", 0); store.putLong("st_unplug", 0)
            } else {
                if (was == 1L) { store.putLong("st_unplug", now); later.postDelayed({ soon(ctx) }, UNPLUG_WAIT + 1500) }
                val at = store.getLong("st_unplug")
                if (at > 0 && now - at >= UNPLUG_WAIT && store.getLong("st_chgsent") == 0L) {
                    store.putLong("st_chgsent", now)
                    if (p.chg) out += Notifier.Msg("🔌 الشاحن اتشال من الأندرويد", batText(b) + " · من الساعة " + clock(at), "al-chg", group = "الأندرويد")
                }
            }
            store.putLong("st_plug", if (plugged) 1 else 2)
            val told = store.getLong("st_low")   // the last low level told: 0, 20 or 10
            if (plugged || b.level >= 30) { if (told > 0) store.putLong("st_low", 0) }
            else if (b.level <= 10 && (told == 0L || told > 10)) {
                store.putLong("st_low", 10)
                if (p.bat) out += Notifier.Msg("🪫 بطارية الأندرويد ${b.level}% وهيفصل قريب", "حطه على الشاحن، وإلا التحويلات والرسايل مش هتوصلك.", "al-bat", group = "الأندرويد")
            } else if (b.level <= 20 && told == 0L) {
                store.putLong("st_low", 20)
                if (p.bat) out += Notifier.Msg("🪫 بطارية الأندرويد ${b.level}%", "ومش على الشاحن. حطه على الشاحن قبل ما يفصل.", "al-bat", group = "الأندرويد")
            }
        }
        // each line's network; airplane mode is the user's own choice, not an alert
        if (phonePerm(ctx) && !airplane(ctx)) {
            val sims = sims(ctx)
            val known = (store.getStr("st_slots") ?: "").split(',').mapNotNull { it.toIntOrNull() }.toSet()
            val seenSlots = HashSet<Int>()
            for (s in sims) { seenSlots += s.slot; out += line(ctx, store, p, s.slot, s.name, s.st == ServiceState.STATE_IN_SERVICE, now) }
            // a SIM that was there and isn't anymore (taken out, or switched off)
            for (slot in known - seenSlots) {
                val lost = store.getLong("st_sig$slot")
                if (lost > 0 && now - lost > 24 * 3600_000L) continue   // gone for a day: forget it
                out += line(ctx, store, p, slot, store.getStr("st_sign$slot") ?: "", false, now)
            }
            val keep = seenSlots + known.filter { store.getLong("st_sig$it").let { l -> l == 0L || now - l <= 24 * 3600_000L } }
            store.putStr("st_slots", keep.sorted().joinToString(","))
            for (s in sims) if (s.name.isNotBlank()) store.putStr("st_sign${s.slot}", s.name)
        }
        if (out.isNotEmpty()) Sync.notify(ctx, store, out)
    }

    private fun line(ctx: Context, store: Store, p: Relay.Prefs, slot: Int, name: String, ok: Boolean, now: Long): List<Notifier.Msg> {
        val k = "st_sig$slot"
        val lost = store.getLong(k)
        val sent = store.getLong(k + "s")
        val who = "خط $slot" + (if (name.isNotBlank()) " ($name)" else "")
        if (ok) {
            if (lost == 0L) return emptyList()
            store.putLong(k, 0); store.putLong(k + "s", 0)
            return if (sent > 0 && p.sig) listOf(Notifier.Msg("📶 الشبكة رجعت لـ$who", "كانت مقطوعة ${dur(now - lost)}", "al-sig$slot", group = "الأندرويد")) else emptyList()
        }
        if (lost == 0L) { store.putLong(k, now); later.postDelayed({ soon(ctx) }, NO_SIGNAL + 5_000L); return emptyList() }
        if (sent == 0L && now - lost >= NO_SIGNAL) {
            store.putLong(k + "s", now)
            if (p.sig) return listOf(Notifier.Msg("📵 $who من غير شبكة", "من ${dur(now - lost)}. التحويلات والرسايل والمكالمات على الخط ده مش هتوصل لحد ما الشبكة ترجع.", "al-sig$slot", group = "الأندرويد"))
        }
        return emptyList()
    }

    // ---------- sending ----------

    /** The state to the server (and the "off the internet" notification, locked now). Blocking. */
    fun send(ctx: Context, force: Boolean = false) {
        val store = Store(ctx)
        if (!enabled(store)) return
        val now = System.currentTimeMillis()
        val st = json(ctx)
        // what the iPhone would see differently (the battery by 5%): sent at once, else at most once a minute
        val sig = listOf(st.optInt("bat") / 5, st.optString("chg"), st.optString("net"), st.optBoolean("air"),
            st.optJSONArray("sims")?.let { a -> (0 until a.length()).joinToString { i -> a.optJSONObject(i)?.let { "${it.optInt("st")}/${it.optInt("lvl")}" } ?: "" } }).joinToString("|")
        if (!force && (now - lastSent < SEND_GAP || (sig == lastSig && now - lastSent < 3 * 60_000L))) return
        val p = Relay.prefs(store)
        val b = battery(ctx)
        val off = if (!p.net) null else Notifier.Msg("⚠️ الأندرويد مش على النت",
            "مفيش أي حاجة منه من ربع ساعة. آخر مرة الساعة ${clock(now)}" + (batText(b).takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "") +
            ". ممكن النت فصل أو البطارية خلصت أو الموبايل وقّف «محافظي».", "al-net", group = "الأندرويد")
        val prevOk = store.getLong("st_ok")
        val r = try { Sync.stat(ctx, store, st, off) } catch (_: Exception) { null } ?: return
        lastSent = now; lastSig = sig
        store.putLong("st_ok", now)
        // the server told the iPhone this phone was gone: say it's back, and since when
        if (r.optLong("back") > 0 && p.net) {
            val gone = if (prevOk > 0) " من الساعة ${clock(prevOk)} (${dur(now - prevOk)})" else ""
            try { Sync.notify(ctx, store, listOf(Notifier.Msg("✓ الأندرويد رجع على النت", "كان مختفي$gone. " + batText(b), "al-net", group = "الأندرويد"))) } catch (_: Exception) { }
        }
        // a request from the iPhone is waiting (a setting changed there): fetch it, even with transfers from the iPhone off
        if (r.optInt("cmds") > 0) try { Remote.fetch(ctx) } catch (_: Exception) { }
    }

    private val queued = AtomicBoolean(false)
    @Volatile private var forced = false

    /**
     * Something changed (or the few-minutes beat): the alerts, then the state. Not on the caller's thread. On a weak
     * network a line's state changes several times a second: the changes that come together are one look, not one each.
     */
    fun soon(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!enabled(Store(app))) return
        if (force) forced = true
        if (!queued.compareAndSet(false, true)) return
        SmsSource.awake(app, "status", 30_000L)
        later.postDelayed({
            io.execute {
                queued.set(false)
                val f = forced; forced = false
                try { check(app) } catch (_: Exception) { }
                try { send(app, f) } catch (_: Exception) { }
                try { Relay.calls(app) } catch (_: Exception) { }   // a missed call the call-log watcher didn't catch (the app was frozen)
                try { AccWatch.look(app) } catch (_: Exception) { }   // «التحويل التلقائي» switched off by the phone
                try { Sync.retry(app) } catch (_: Exception) { }   // an account that didn't go up
            }
        }, if (force) 300L else 2_500L)
    }

    // ---------- listening (while the watcher service lives) ----------

    /** Battery and charger, the internet coming back, each line's network, and the call log. Returns how to stop. */
    fun watch(ctx: Context, h: Handler): () -> Unit {
        val app = ctx.applicationContext
        val stops = ArrayList<() -> Unit>()
        var level = -1
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == Intent.ACTION_BATTERY_CHANGED) {
                    val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    if (l == level) return
                    level = l
                }
                soon(app, force = i.action != Intent.ACTION_BATTERY_CHANGED)
            }
        }
        try {
            val f = IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED); addAction(Intent.ACTION_BATTERY_CHANGED) }
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, null, h, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(r, f, null, h)
            stops += { try { app.unregisterReceiver(r) } catch (_: Exception) { } }
        } catch (_: Exception) { }
        // back on the internet: the state now (and the "back" notification if the iPhone was told it was gone)
        try {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { later.postDelayed({ soon(app, force = true) }, 2_000L) }
            }
            if (cm != null) { cm.registerDefaultNetworkCallback(cb, h); stops += { try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) { } } }
        } catch (_: Exception) { }
        // each line's network, the moment it changes (Android 12+)
        if (Build.VERSION.SDK_INT >= 31 && phonePerm(app)) {
            val tm = app.getSystemService(TelephonyManager::class.java)
            for (s in try { sims(app) } catch (_: Exception) { emptyList() }) try {
                val t = tm?.createForSubscriptionId(s.sub) ?: continue
                val cb = object : TelephonyCallback(), TelephonyCallback.ServiceStateListener {
                    override fun onServiceStateChanged(ss: ServiceState) { soon(app) }
                }
                t.registerTelephonyCallback({ it.run() }, cb)
                stops += { try { t.unregisterTelephonyCallback(cb) } catch (_: Exception) { } }
            } catch (_: Exception) { }
        }
        // a call ended: the call log changes, and a missed one goes to the iPhone
        try {
            val o = object : ContentObserver(h) { override fun onChange(selfChange: Boolean, uri: Uri?) { Relay.callsSoon(app) } }
            app.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, o)
            stops += { try { app.contentResolver.unregisterContentObserver(o) } catch (_: Exception) { } }
        } catch (_: Exception) { }
        soon(app, force = true)
        return { for (s in stops) s() }
    }
}
