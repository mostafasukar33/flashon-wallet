package com.flashon.wallet

import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.CallLog
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import com.flashon.wallet.core.SmsKind
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * «إشعارات الآيفون»: what reaches this phone, told on the iPhone too, for someone who leaves the Android at home.
 * Wallet SMS already have their own. This adds, each one on or off (from here or from the iPhone):
 *  - the other SMS: codes (the code written big, and Bark's «Copy»), people, services and offers;
 *  - missed calls on this phone's lines (from the call log, or from the phone app's notification);
 *  - notifications of apps the user picks (WhatsApp, the bank…), from notification access.
 * All of it locked with the link's key like every notification, so the server and Apple can't read it.
 */
object Relay {
    class Prefs(
        val codes: Boolean, val people: Boolean, val svc: Boolean, val calls: Boolean,
        val bat: Boolean, val chg: Boolean, val sig: Boolean, val net: Boolean, val apps: Set<String>
    )

    private val BOOLS = listOf("codes", "people", "svc", "calls", "bat", "chg", "sig", "net")
    private val DEFAULTS = mapOf("codes" to true, "people" to true, "svc" to false, "calls" to true,
        "bat" to true, "chg" to true, "sig" to true, "net" to true)
    private val PKG = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val io = Executors.newSingleThreadExecutor()

    fun prefs(store: Store): Prefs {
        val j = try { JSONObject(store.getStr("rl_prefs") ?: "{}") } catch (_: Exception) { JSONObject() }
        fun b(k: String) = j.optBoolean(k, DEFAULTS[k] ?: false)
        val apps = HashSet<String>()
        j.optJSONArray("apps")?.let { for (i in 0 until it.length()) it.optString(i).takeIf { p -> PKG.matches(p) }?.let { p -> apps += p } }
        return Prefs(b("codes"), b("people"), b("svc"), b("calls"), b("bat"), b("chg"), b("sig"), b("net"), apps)
    }

    /** Changes some of the choices (only these keys, only true/false and package names). From here or from the iPhone. */
    fun setPrefs(ctx: Context, store: Store, change: JSONObject) {
        val j = try { JSONObject(store.getStr("rl_prefs") ?: "{}") } catch (_: Exception) { JSONObject() }
        for (k in BOOLS) if (change.has(k)) j.put(k, change.optBoolean(k))
        change.optJSONArray("apps")?.let { a ->
            val out = JSONArray()
            for (i in 0 until minOf(a.length(), 30)) a.optString(i).takeIf { PKG.matches(it) && it != ctx.packageName }?.let { out.put(it) }
            j.put("apps", out)
        }
        store.putStr("rl_prefs", j.toString())
        // the "off the internet" alert lives on the server: tell it now if that one changed
        if (change.has("net")) Status.soon(ctx, force = true)
    }

    fun callPerm(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    /** For the screens (here and on the iPhone): the choices, the permissions behind them, and the apps seen lately. */
    fun json(ctx: Context, store: Store): JSONObject {
        val p = prefs(store)
        val o = JSONObject()
        for (k in BOOLS) o.put(k, when (k) { "codes" -> p.codes; "people" -> p.people; "svc" -> p.svc; "calls" -> p.calls
            "bat" -> p.bat; "chg" -> p.chg; "sig" -> p.sig; else -> p.net })
        o.put("apps", JSONArray(p.apps.toList()))
        o.put("callPerm", callPerm(ctx))
        o.put("listen", NoteListener.granted(ctx))
        o.put("seen", JSONArray().apply { for ((pkg, label) in seenApps(store)) put(JSONObject().put("p", pkg).put("n", label)) })
        return o
    }

    // ---------- the other SMS ----------

    private val SMS_LOCK = Any()

    /**
     * The inbox's new messages since the last look (by row id), the wallet ones left to their own notifications.
     * Called right after an SMS is saved, and from every read of the inbox (so the phone's own SMS app works too).
     * Blocking.
     */
    fun inbox(ctx: Context) = synchronized(SMS_LOCK) {
        val store = Store(ctx)
        if (!Sync.isOn(store) || !SmsSource.hasPermission(ctx)) return
        val last = store.getLong("rl_sms")
        val rows = ArrayList<Array<Any?>>()
        try {
            ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.SUBSCRIPTION_ID),
                if (last > 0) Telephony.Sms._ID + ">?" else null, if (last > 0) arrayOf(last.toString()) else null,
                Telephony.Sms._ID + (if (last > 0) " ASC" else " DESC"))?.use { c ->
                var n = 0
                while (c.moveToNext() && n++ < 60) {
                    rows += arrayOf(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3), if (c.isNull(4)) -1 else c.getInt(4))
                    if (last == 0L) break   // the first time: only where to start from
                }
            }
        } catch (_: Exception) { return }
        if (rows.isEmpty()) return
        store.putLong("rl_sms", rows.maxOf { it[0] as Long })
        if (last == 0L) return   // from now on, not the old ones
        val p = prefs(store)
        if (!p.codes && !p.people && !p.svc) return
        val now = System.currentTimeMillis()
        val names = SmsApp.Names(ctx, store)
        val two = Status.lineCount(ctx) > 1
        val out = ArrayList<Notifier.Msg>()
        for (r in rows) {
            val id = r[0] as Long; val addr = r[1] as String; val body = (r[2] as String).trim(); val at = r[3] as Long; val sub = r[4] as Int
            if (body.isEmpty() || Remote.isWake(body) || now - at > 30 * 60_000L) continue
            val kind = SmsKind.kind(addr, body)
            val who = (names.of(addr) ?: addr).take(40)
            val line = if (two) Status.lineOf(ctx, sub)?.let { " · خط $it" } ?: "" else ""
            out += when (kind) {
                SmsKind.CODE -> if (!p.codes) continue else {
                    val code = SmsKind.code(body) ?: continue
                    Notifier.Msg("🔑 $code", "$who$line: " + body.take(220), "m$id", group = "أكواد", copy = code)
                }
                SmsKind.PERSON -> if (!p.people) continue else Notifier.Msg("💬 $who$line", body.take(500), "m$id", group = "رسايل")
                SmsKind.SERVICE -> if (!p.svc) continue else Notifier.Msg("📢 $who$line", body.take(300), "m$id", group = "رسايل", level = "active")
                else -> continue
            }
        }
        if (out.isNotEmpty()) Sync.notify(ctx, store, out)
    }

    // ---------- missed calls ----------

    private val CALL_LOCK = Any()

    /** Missed calls in the call log since the last look. Blocking. */
    fun calls(ctx: Context) = synchronized(CALL_LOCK) {
        val store = Store(ctx)
        if (!Sync.isOn(store) || !callPerm(ctx)) return
        val last = store.getLong("rl_call")
        class Call(val id: Long, val number: String, val name: String?, val at: Long, val type: Int, val acct: String?)
        val rows = ArrayList<Call>()
        try {
            ctx.contentResolver.query(CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.PHONE_ACCOUNT_ID),
                if (last > 0) CallLog.Calls._ID + ">?" else null, if (last > 0) arrayOf(last.toString()) else null,
                CallLog.Calls._ID + (if (last > 0) " ASC" else " DESC"))?.use { c ->
                var n = 0
                while (c.moveToNext() && n++ < 40) {
                    rows += Call(c.getLong(0), c.getString(1) ?: "", c.getString(2), c.getLong(3), c.getInt(4), c.getString(5))
                    if (last == 0L) break
                }
            }
        } catch (_: Exception) { return }
        if (rows.isEmpty()) return
        store.putLong("rl_call", rows.maxOf { it.id })
        if (last == 0L || !prefs(store).calls) return
        val now = System.currentTimeMillis()
        val missed = rows.filter { it.type == CallLog.Calls.MISSED_TYPE && now - it.at < 30 * 60_000L }
        if (missed.isEmpty()) return
        val names = SmsApp.Names(ctx, store)
        val two = Status.lineCount(ctx) > 1
        val out = ArrayList<Notifier.Msg>()
        // the same number calling several times: one notification that says how many
        for ((num, calls) in missed.groupBy { it.number }) {
            val c = calls.last()
            val hidden = num.isBlank() || num.startsWith("-")
            val who = (if (hidden) null else c.name?.takeIf { it.isNotBlank() } ?: names.of(num)) ?: if (hidden) "رقم مخفي" else num
            val line = if (two) c.acct?.toIntOrNull()?.let { Status.lineOf(ctx, it) }?.let { " · خط $it" } ?: "" else ""
            val times = if (calls.size > 1) " · ${calls.size} مرات" else ""
            val text = (if (!hidden && who != num) "$num · " else "") + Status.clock(c.at) + line + times
            out += Notifier.Msg("📞 مكالمة فايتة من $who", text, "c" + c.id, group = "مكالمات",
                url = if (hidden) null else "tel:" + num.filter { it.isDigit() || it == '+' })
        }
        Sync.notify(ctx, store, out)
    }

    /** A call just ended (the call log changed): look a moment later, once the phone wrote it. */
    fun callsSoon(ctx: Context) {
        val app = ctx.applicationContext
        if (!callPerm(app)) return
        SmsSource.awake(app, "calls", 20_000L)
        io.execute { try { Thread.sleep(1500); calls(app) } catch (_: Exception) { } }
    }

    // ---------- other apps' notifications ----------

    @Volatile private var seenCache: LinkedHashMap<String, String>? = null
    private val SEEN_LOCK = Any()
    private val lastText = HashMap<String, String>()
    private val recent = ArrayDeque<Long>()

    /** Apps that showed a notification lately (package → name), newest first: the choices on the screens. */
    fun seenApps(store: Store): Map<String, String> = synchronized(SEEN_LOCK) {
        seenCache ?: LinkedHashMap<String, String>().also { m ->
            try { val a = JSONArray(store.getStr("rl_seen") ?: "[]"); for (i in 0 until a.length()) a.optJSONArray(i)?.let { m[it.optString(0)] = it.optString(1) } } catch (_: Exception) { }
            seenCache = m
        }
    }

    private fun remember(ctx: Context, store: Store, pkg: String) {
        val m = seenApps(store)
        if (m.keys.firstOrNull() == pkg) return
        val label = try { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        synchronized(SEEN_LOCK) {
            val n = LinkedHashMap<String, String>(); n[pkg] = label.take(40)
            for ((k, v) in m) if (k != pkg && n.size < 25) n[k] = v
            seenCache = n
            store.putStr("rl_seen", JSONArray().apply { for ((k, v) in n) put(JSONArray().put(k).put(v)) }.toString())
        }
        // a new app in the list: the iPhone's choices too
        if (!m.containsKey(pkg)) io.execute { try { Sync.pushIfOn(ctx, store) } catch (_: Exception) { } }
    }

    /** The title and the text a notification shows (for a chat: the last message, with who wrote it in a group). */
    private fun textOf(n: Notification): Pair<String, String>? {
        val e = n.extras ?: return null
        val conv = e.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        var title = (conv ?: e.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "").trim()
        var text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""
        @Suppress("DEPRECATION")
        val msgs = try { e.getParcelableArray(Notification.EXTRA_MESSAGES) } catch (_: Exception) { null }
        val lastMsg = msgs?.lastOrNull() as? Bundle
        if (lastMsg != null) {
            val t = lastMsg.getCharSequence("text")?.toString()?.trim()
            val who = lastMsg.getCharSequence("sender")?.toString()?.trim()
            if (!t.isNullOrEmpty()) text = if (conv != null && !who.isNullOrEmpty()) "$who: $t" else t
            if (title.isEmpty() && !who.isNullOrEmpty()) title = who
        }
        if (title.isEmpty() && text.isEmpty()) return null
        return Pair(title, text)
    }

    /** Every notification this phone shows (from notification access). Runs off the main thread. */
    fun note(ctx: Context, sbn: StatusBarNotification) {
        val app = ctx.applicationContext
        val pkg = sbn.packageName ?: return
        val n = sbn.notification ?: return
        if (pkg == app.packageName || pkg == "android" || pkg == "com.android.systemui") return
        if ((n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY)) != 0) return
        if (n.category in setOf(Notification.CATEGORY_SERVICE, Notification.CATEGORY_PROGRESS, Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_SYSTEM, Notification.CATEGORY_CALL)) return
        val store = Store(app)
        if (!Sync.isOn(store)) return
        val (title, text) = textOf(n) ?: return
        val dialer = try { app.getSystemService(TelecomManager::class.java)?.defaultDialerPackage } catch (_: Exception) { null }
        val p = prefs(store)
        // a missed call: from the call log when allowed (exact), else from the phone app's notification
        if (n.category == Notification.CATEGORY_MISSED_CALL || (pkg == dialer && n.category == null && Regex("فائت|فايت|missed", RegexOption.IGNORE_CASE).containsMatchIn(title + " " + text))) {
            if (p.calls && !callPerm(app)) send(app, store, "$pkg/${sbn.key}", Notifier.Msg("📞 $title", text, "c" + (sbn.key.hashCode() and 0x7fffffff), group = "مكالمات"))
            return
        }
        if (pkg == dialer || NoteListener.isSmsApp(app, pkg)) return   // calls and SMS have their own
        remember(app, store, pkg)
        if (pkg !in p.apps) return
        val label = seenApps(store)[pkg] ?: pkg
        send(app, store, "$pkg/${sbn.key}", Notifier.Msg("$label · " + title.take(60), text.take(500), "n" + (sbn.key.hashCode() and 0x7fffffff), group = label))
    }

    /** Once per text (apps update the same notification over and over), and at most 20 a minute. */
    private fun send(app: Context, store: Store, key: String, m: Notifier.Msg) {
        val sig = m.title + "\n" + m.text
        synchronized(lastText) {
            if (lastText[key] == sig) return
            if (lastText.size > 200) lastText.clear()
            lastText[key] = sig
            val now = System.currentTimeMillis()
            while (recent.isNotEmpty() && now - recent.first() > 60_000L) recent.removeFirst()
            if (recent.size >= 20) return
            recent.addLast(now)
        }
        SmsSource.awake(app, "relay", 30_000L)
        io.execute { try { Sync.notify(app, store, listOf(m)) } catch (_: Exception) { } }
    }

    /** For the server log: which ones are on (no content). */
    fun diag(ctx: Context, store: Store): String {
        val p = prefs(store)
        return ";rl=" + listOf(p.codes to "o", p.people to "p", p.svc to "s", p.calls to "c", p.bat to "b", p.chg to "g", p.sig to "n", p.net to "i")
            .filter { it.first }.joinToString("") { it.second } + "/" + p.apps.size + ";clog=" + (if (callPerm(ctx)) 1 else 0)
    }
}
