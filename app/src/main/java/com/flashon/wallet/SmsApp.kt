package com.flashon.wallet

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The fix that doesn't depend on the phone: محافظي as the phone's SMS app.
 *
 * Infinix / Tecno (XOS) freeze a closed app whatever it does. The server log (v19) showed it: the
 * foreground service was up, battery saving was off, and the alarm-clock alarm still stopped after
 * an hour and the app stayed frozen 9.4 hours, until it was opened.
 *
 * But Android hands every SMS to the default SMS app first (SMS_DELIVER), because that app is the
 * one that saves it in the inbox, and Android lets it run for that. A phone that held it back would
 * lose people's messages. So with محافظي as the SMS app, a wallet SMS reaches the iPhone the moment
 * it lands, frozen or not. The price: محافظي saves, shows and sends all the SMS on that phone (a
 * simple messages screen, a notification for each message); MMS isn't opened. The user can go back
 * to the old SMS app any time, and finds every message there.
 */
object SmsApp {
    const val ACTION_CHAT = "com.flashon.wallet.CHAT"

    fun isDefault(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
        else Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName
    } catch (_: Exception) { false }

    /** Can this phone make it the SMS app at all (a phone with SIM, a role that exists). */
    fun available(ctx: Context): Boolean = try {
        ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) &&
            (Build.VERSION.SDK_INT < 29 || ctx.getSystemService(RoleManager::class.java)?.isRoleAvailable(RoleManager.ROLE_SMS) == true)
    } catch (_: Exception) { false }

    /** Android's own "make it the SMS app?" question, or null if it can't be asked (then: default apps settings). */
    fun requestIntent(ctx: Context): Intent? = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = ctx.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) rm.createRequestRoleIntent(RoleManager.ROLE_SMS) else null
        } else {
            @Suppress("DEPRECATION")
            Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, ctx.packageName)
        }
    } catch (_: Exception) { null }

    /** For the screens: is it the SMS app, can it be, since when, unread messages. Keeps "since when" up to date. */
    fun json(ctx: Context, store: Store): JSONObject {
        val on = isDefault(ctx)
        val at = store.getLong("smsapp_at")
        if (on && at == 0L) store.putLong("smsapp_at", System.currentTimeMillis())
        if (!on && at != 0L) store.putLong("smsapp_at", 0)
        return JSONObject().put("on", on).put("can", available(ctx)).put("at", store.getLong("smsapp_at"))
            .put("ch", if (on) channelLevel(ctx) else -1)
            .put("unread", if (on) unread(ctx) else 0).put("lines", if (on) unreadByLine(ctx) else JSONArray())
    }

    private fun unread(ctx: Context): Int = try {
        ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms._ID), Telephony.Sms.READ + "=0", null, null)?.use { it.count } ?: 0
    } catch (_: Exception) { 0 }

    // ---------- incoming ----------

    /** Saves a new SMS in the phone's inbox (the SMS app's job: nobody else does it any more). Returns its conversation, or -1. */
    fun saveIncoming(ctx: Context, m: SmsReceiver.In): Long {
        val thread = try { Telephony.Threads.getOrCreateThreadId(ctx, m.sender) } catch (_: Exception) { -1L }
        // some phones save it themselves even for another SMS app: don't show it twice
        val already = try {
            ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                Telephony.Sms.ADDRESS + "=? AND " + Telephony.Sms.BODY + "=? AND " + Telephony.Sms.DATE + ">?",
                arrayOf(m.sender, m.body, (System.currentTimeMillis() - 120_000L).toString()), null)?.use { it.count > 0 } ?: false
        } catch (_: Exception) { false }
        if (already) return thread
        val v = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, m.sender)
            put(Telephony.Sms.BODY, m.body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.DATE_SENT, m.sentAt)
            put(Telephony.Sms.READ, 0)
            put(Telephony.Sms.SEEN, 0)
            put(Telephony.Sms.PROTOCOL, m.pid)
            m.center?.let { put(Telephony.Sms.SERVICE_CENTER, it) }
            if (m.sub >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, m.sub)
            if (thread > 0) put(Telephony.Sms.THREAD_ID, thread)
        }
        ctx.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, v)
        newSub(m.sub)
        return thread
    }

    /** The messages channel (see [Tone]: the old "msgs" stayed silent on the Infinix). */
    const val CH_MSGS = Tone.CH_MSGS

    private fun channel(ctx: Context): NotificationManager? = Tone.channels(ctx)

    /** How loud the messages channel is now (4 = with sound and pop-up, less = quiet or off), for the screen and the log. */
    fun channelLevel(ctx: Context): Int = Tone.level(ctx, CH_MSGS)

    private fun canNotify(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun noteId(thread: Long, sender: String) = 50000 + (if (thread > 0) (thread % 100000).toInt() else (sender.hashCode() and 0xffff))

    /** The conversation's unread messages, oldest first (shown in the notification like a messages app). */
    private fun unreadOf(ctx: Context, thread: Long, max: Int): List<Pair<String, Long>> {
        if (thread <= 0) return emptyList()
        val out = ArrayList<Pair<String, Long>>()
        try {
            ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.BODY, Telephony.Sms.DATE),
                Telephony.Sms.THREAD_ID + "=? AND " + Telephony.Sms.READ + "=0", arrayOf(thread.toString()), Telephony.Sms.DATE + " DESC")?.use { c ->
                while (c.moveToNext() && out.size < max) out += Pair(c.getString(0) ?: "", c.getLong(1))
            }
        } catch (_: Exception) { }
        return out.reversed()
    }

    /**
     * A notification for a new SMS, like a messages app: with sound, the conversation's new messages, a «رد»
     * box to answer from the notification, and «اتقرت». Tapping it opens that conversation in «محافظي».
     */
    fun notify(ctx: Context, store: Store, m: SmsReceiver.In, thread: Long, money: Boolean = false) {
        if (!canNotify(ctx) || MainActivity.viewing(thread)) return
        val nm = channel(ctx) ?: return
        // money in or out: the cashier sound; any other message: the phone's notification sound
        val ch = if (money) Tone.CH_MONEY else CH_MSGS
        val id = noteId(thread, m.sender)
        val name = Names(ctx, store).of(m.sender) ?: m.sender
        val open = PendingIntent.getActivity(ctx, id,
            Intent(ctx, MainActivity::class.java).setAction(ACTION_CHAT).putExtra("thread", thread).putExtra("addr", m.sender).putExtra("sub", m.sub)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun act(action: String) = Intent(ctx, SmsReplyReceiver::class.java).setAction(action)
            .putExtra("thread", thread).putExtra("addr", m.sender).putExtra("sub", m.sub)
        val read = PendingIntent.getBroadcast(ctx, id * 2, act(SmsReplyReceiver.READ), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(ctx, ch)
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(0xFF1E5AA8.toInt())
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setWhen(System.currentTimeMillis()).setShowWhen(true)
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "اتقرت", read).build())
        if (canReply(m.sender)) {
            // "send" from the notification needs a mutable intent (Android fills in the typed text)
            val mut = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val reply = PendingIntent.getBroadcast(ctx, id * 2 + 1, act(SmsReplyReceiver.REPLY), mut or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null, "رد", reply)
                .addRemoteInput(android.app.RemoteInput.Builder(SmsReplyReceiver.KEY).setLabel("اكتب رد").build()).build())
        }
        val msgs = unreadOf(ctx, thread, 6).ifEmpty { listOf(Pair(m.body, System.currentTimeMillis())) }
        if (Build.VERSION.SDK_INT >= 28) {
            val who = android.app.Person.Builder().setName(name).build()
            val style = Notification.MessagingStyle(android.app.Person.Builder().setName("أنا").build())
            for ((body, at) in msgs) style.addMessage(body, at, who)
            b.setStyle(style).setContentTitle(name).setContentText(msgs.last().first)
        } else {
            b.setContentTitle(name).setContentText(m.body).setStyle(Notification.BigTextStyle().bigText(msgs.joinToString("\n") { it.first }))
        }
        Tone.post(ctx, nm, id, b.build(), ch)
    }

    /** A number one can answer (not a sender name like "VF-Cash"). */
    fun canReply(addr: String) = addr.count { it.isDigit() } >= 3 && addr.none { it.isLetter() }

    /** Marks a conversation read (and its notification goes). With [upto], only the messages up to that time (what the iPhone showed). */
    fun markRead(ctx: Context, thread: Long, addr: String, upto: Long = 0L, line: Int = -1) {
        if (thread > 0 && isDefault(ctx)) try {
            val only = lineOnly(ctx, line)
            if (only != null) {
                // one SIM line's messages only: the other line's stay unread under its own tab
                val ids = threadLines(ctx, thread, only.second).filter { it.line == line && !it.read && (upto <= 0 || it.date <= upto) }.map { it.id }
                readIds(ctx, ids)
            } else ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, ContentValues().apply { put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1) },
                Telephony.Sms.THREAD_ID + "=? AND " + Telephony.Sms.READ + "=0" + (if (upto > 0) " AND " + Telephony.Sms.DATE + "<=?" else ""),
                if (upto > 0) arrayOf(thread.toString(), upto.toString()) else arrayOf(thread.toString()))
        } catch (_: Exception) { }
        cancelNote(ctx, thread, addr)
    }

    /** [line] and the phone's lines when the screen asked for one line and there are two; else null (the whole conversation). */
    private fun lineOnly(ctx: Context, line: Int): Pair<Int, List<Int>>? {
        if (line < 0) return null
        val ls = subs(ctx)
        return if (ls.size > 1 && line in ls) Pair(line, ls) else null
    }

    private class LineRow(val id: Long, val line: Int, val date: Long, val read: Boolean)

    /** Each message of one conversation with its SIM line, the same way [threads] puts it under a tab. */
    private fun threadLines(ctx: Context, thread: Long, ls: List<Int>): List<LineRow> {
        val raw = ArrayList<LongArray>()   // id, sub, date, read
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.DATE, Telephony.Sms.READ),
                Telephony.Sms.THREAD_ID + "=?", arrayOf(thread.toString()), Telephony.Sms.DATE + " DESC")?.use { c ->
                while (c.moveToNext()) raw += longArrayOf(c.getLong(0), if (c.isNull(1)) -1L else c.getLong(1), c.getLong(2), c.getLong(3))
            }
        } catch (_: Exception) { }
        val subsOf = raw.map { it[1].toInt() }
        val ln = lineOf(subsOf, ls)
        return raw.mapIndexed { i, r -> LineRow(r[0], ln[i], r[2], r[3] != 0L) }
    }

    /** Lines for one conversation's messages (newest first): own SIM if it's one of [ls], else the conversation's newest line, else line 1. */
    private fun lineOf(subs: List<Int>, ls: List<Int>): List<Int> {
        val conv = subs.firstOrNull { it in ls } ?: (ls.firstOrNull() ?: -1)
        return subs.map { if (it in ls) it else conv }
    }

    private fun readIds(ctx: Context, ids: List<Long>) {
        for (part in ids.chunked(200)) if (part.isNotEmpty()) try {
            ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, ContentValues().apply { put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1) },
                Telephony.Sms._ID + " IN (" + part.joinToString(",") + ")", null)
        } catch (_: Exception) { }
    }

    fun cancelNote(ctx: Context, thread: Long, sender: String) {
        try { ctx.getSystemService(NotificationManager::class.java)?.cancel(noteId(thread, sender)) } catch (_: Exception) { }
    }

    /** A picture/video message (MMS): محافظي doesn't open those, so it only says one came. */
    fun notifyMms(ctx: Context) {
        if (!canNotify(ctx)) return
        val nm = channel(ctx) ?: return
        val open = PendingIntent.getActivity(ctx, 49999, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "وصلت رسالة فيها صورة أو فيديو (MMS)، و«محافظي» مبيفتحش النوع ده. لو مستنيها، رجّع تطبيق الرسايل القديم من الإعدادات ← التطبيقات الافتراضية."
        nm.notify(49999, Notification.Builder(ctx, CH_MSGS)
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(0xFF1E5AA8.toInt())
            .setContentTitle("رسالة صور أو فيديو")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

    // ---------- sending ----------

    private fun manager(ctx: Context, sub: Int): SmsManager {
        if (Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            if (base != null) return if (sub >= 0) base.createForSubscriptionId(sub) else base
        }
        @Suppress("DEPRECATION")
        return if (sub >= 0) SmsManager.getSmsManagerForSubscriptionId(sub) else SmsManager.getDefault()
    }

    /** The SIM to send on: the conversation's, else the phone's SMS SIM, else the one the last SMS came on. */
    private fun pickSub(ctx: Context, hint: Int): Int {
        if (valid(hint)) return hint
        val def = try { SmsManager.getDefaultSmsSubscriptionId() } catch (_: Exception) { -1 }
        if (valid(def)) return def
        return subs(ctx).firstOrNull() ?: -1
    }

    /** A SIM that's in the phone now (an old id from a removed SIM fails every send). */
    fun valid(sub: Int): Boolean {
        if (sub < 0 || sub == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return false
        if (Build.VERSION.SDK_INT >= 29) return try { SubscriptionManager.getSlotIndex(sub) >= 0 } catch (_: Exception) { true }
        return true
    }

    @Volatile private var subsSeen: Set<Int> = emptySet()
    @Volatile private var subsAt = 0L
    private const val SUBS_FOR = 10 * 60_000L

    /** A message on a SIM that isn't known yet: the lines are read again. */
    private fun newSub(sub: Int) { if (sub >= 0 && sub !in subsSeen) subsAt = 0L }

    /**
     * The SIMs messages came on lately and still in the phone, line 1 first (no phone permission needed). Every screen
     * and every upload asks for them, so the 3000 messages behind the answer are read once in ten minutes, not each time.
     */
    fun subs(ctx: Context): List<Int> {
        var seen = subsSeen
        val now = SystemClock.elapsedRealtime()
        if (seen.isEmpty() || subsAt == 0L || now - subsAt > SUBS_FOR) {
            val got = LinkedHashSet<Int>()
            try {
                ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.SUBSCRIPTION_ID), null, null, Telephony.Sms.DATE + " DESC")?.use { c ->
                    var n = 0
                    while (c.moveToNext() && n++ < 3000) if (!c.isNull(0)) got += c.getInt(0)
                }
            } catch (_: Exception) { }
            seen = got; subsSeen = got; subsAt = now
        }
        val ok = seen.filter { valid(it) }
        return if (Build.VERSION.SDK_INT >= 29) ok.sortedBy { try { SubscriptionManager.getSlotIndex(it) } catch (_: Exception) { 9 } } else ok.sorted()
    }

    private fun markFailed(ctx: Context, rowId: Long, why: String) {
        try { ctx.contentResolver.update(ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, rowId), ContentValues().apply { put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED) }, null, null) } catch (_: Exception) { }
        noteFail(ctx, rowId, why)
    }

    /** Why a send failed, by message, for the screen and the server log. */
    fun noteFail(ctx: Context, rowId: Long, why: String) {
        val st = Store(ctx)
        st.putStr("sms_last", why)
        if (rowId <= 0) return
        val o = try { JSONObject(st.getStr("sms_fail") ?: "{}") } catch (_: Exception) { JSONObject() }
        o.put(rowId.toString(), why)
        val keys = o.keys().asSequence().toList()
        if (keys.size > 60) for (k in keys.take(keys.size - 60)) o.remove(k)
        st.putStr("sms_fail", o.toString())
    }

    fun failOf(ctx: Context): JSONObject = try { JSONObject(Store(ctx).getStr("sms_fail") ?: "{}") } catch (_: Exception) { JSONObject() }

    /** Removes one SMS (a failed one, before sending it again). */
    fun delete(ctx: Context, id: Long) {
        try { ctx.contentResolver.delete(ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id), null, null) } catch (_: Exception) { }
    }

    /** Sends an SMS and keeps it in the conversation (the SMS app has to save what it sends too). Blocking. */
    fun send(ctx: Context, to: String, text: String, subHint: Int): Boolean {
        val app = ctx.applicationContext
        val body = text.trim()
        val addrs = to.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (addrs.isEmpty() || body.isEmpty()) return false
        val sub = pickSub(app, subHint)
        newSub(sub)
        var ok = true
        for (addr in addrs) {
            var rowId = -1L
            try {
                val sm = manager(app, sub)
                val thread = try { Telephony.Threads.getOrCreateThreadId(app, addr) } catch (_: Exception) { -1L }
                var uri: Uri? = null
                if (isDefault(app)) uri = try {
                    app.contentResolver.insert(Telephony.Sms.Outbox.CONTENT_URI, ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, addr)
                        put(Telephony.Sms.BODY, body)
                        put(Telephony.Sms.DATE, System.currentTimeMillis())
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.SEEN, 1)
                        if (sub >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, sub)
                        if (thread > 0) put(Telephony.Sms.THREAD_ID, thread)
                    })
                } catch (_: Exception) { null }
                rowId = uri?.lastPathSegment?.toLongOrNull() ?: -1L
                val parts = sm.divideMessage(body)
                // mutable, so the phone can add its error code when it fails (shown on the screen)
                val mut = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val sent = ArrayList<PendingIntent?>()
                for (i in parts.indices) sent += if (i == parts.size - 1 && rowId > 0)
                    PendingIntent.getBroadcast(app, (rowId % Int.MAX_VALUE).toInt(),
                        Intent(app, SmsSentReceiver::class.java).setData(ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, rowId)),
                        mut or PendingIntent.FLAG_ONE_SHOT)
                else null
                if (parts.size > 1) sm.sendMultipartTextMessage(addr, null, parts, sent, null)
                else sm.sendTextMessage(addr, null, body, sent.firstOrNull(), null)
            } catch (e: Exception) {
                ok = false
                // it never left: don't leave it "sending" forever
                val why = (if (e is SecurityException) "perm" else "ex") + ":" + e.javaClass.simpleName + ";sub=" + sub
                if (rowId > 0) markFailed(app, rowId, why) else noteFail(app, -1, why)
            }
        }
        return ok
    }

    // ---------- the messages screen ----------

    /** Conversations, newest first: name, last message, unread count. Blocking. */
    private class Row(val thread: Long, val addr: String, val body: String, val date: Long, val out: Boolean, val read: Boolean, val sub: Int)

    /** The messages, newest first (no drafts). Blocking. */
    private fun rows(ctx: Context, max: Int): List<Row> {
        val out = ArrayList<Row>()
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.SUBSCRIPTION_ID),
                null, null, Telephony.Sms.DATE + " DESC")?.use { c ->
                while (c.moveToNext() && out.size < max) {
                    val type = c.getInt(4)
                    if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue
                    out += Row(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3), type != Telephony.Sms.MESSAGE_TYPE_INBOX,
                        c.getInt(5) != 0, if (c.isNull(6)) -1 else c.getInt(6))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    /**
     * Which SIM line each message is on: its own when the phone wrote it; when not (or a SIM that's gone), the
     * line its conversation's other messages are on, and only then line 1.
     */
    private fun lines(rows: List<Row>, lines: List<Int>): (Row) -> Int {
        val byThread = HashMap<Long, Int>()
        for (r in rows) if (r.sub in lines && !byThread.containsKey(r.thread)) byThread[r.thread] = r.sub
        return { r -> if (r.sub in lines) r.sub else byThread[r.thread] ?: (lines.firstOrNull() ?: -1) }
    }

    private val CODE = Regex("otp|code|كود|رمز|verification|verify|تحقق|التحقق|تفعيل|passcode|password|كلمة المرور|كلمه المرور|الرقم السري المؤقت", RegexOption.IGNORE_CASE)
    private val DIGITS = Regex("(?<!\\d)\\d{4,8}(?!\\d)")

    /**
     * The kind of a conversation, for the filters: w = wallet (Vodafone / Etisalat Cash), p = a person
     * (a phone number), o = codes (OTP), s = services and offers (a sender name).
     */
    private fun kindOf(key: String, addr: String, msgs: List<Row>): String {
        val last = msgs.firstOrNull()?.date ?: 0L
        kindMem[key]?.let { if (it.date == last && it.count == msgs.size) return it.kind }
        val k = kindOf(addr, msgs)
        if (kindMem.size > 1500) kindMem.clear()
        kindMem[key] = Kind(last, msgs.size, k)
        return k
    }

    /** The last answer for each conversation (its newest message and how many it had then). */
    private class Kind(val date: Long, val count: Int, val kind: String)
    private val kindMem = ConcurrentHashMap<String, Kind>()

    private fun kindOf(addr: String, msgs: List<Row>): String {
        if (msgs.any { SmsSource.isWallet(it.addr, it.body) }) return "w"
        if (canReply(addr)) return "p"
        val last = msgs.firstOrNull()?.body ?: ""
        val n = com.flashon.wallet.core.Parser.normalize(last)
        return if (CODE.containsMatchIn(n) && DIGITS.containsMatchIn(n)) "o" else "s"
    }

    /**
     * Conversations, newest first, one per conversation and SIM line (the screen shows a tab for each line):
     * name, last message on that line, unread count, kind (for the filters).
     */
    fun threads(ctx: Context, store: Store): JSONObject {
        val names = Names(ctx, store)
        val ls = subs(ctx)
        val all = rows(ctx, 5000)
        val lineOf = lines(all, ls)
        val groups = LinkedHashMap<String, MutableList<Row>>()
        for (r in all) { val k = r.thread.toString() + "/" + lineOf(r); val g = groups[k]; if (g != null) g += r else if (groups.size < 300) groups[k] = mutableListOf(r) }
        val perLine = LinkedHashMap<Int, Int>().apply { for (x in ls) put(x, 0) }
        var unread = 0
        val out = JSONArray()
        for ((k, g) in groups) {
            val top = g.first()
            val line = lineOf(top)
            val un = g.count { !it.out && !it.read }
            unread += un; if (un > 0) perLine[line] = (perLine[line] ?: 0) + un
            out.put(JSONObject().put("id", top.thread.toString()).put("addr", top.addr).put("name", names.of(top.addr) ?: JSONObject.NULL)
                .put("snippet", top.body.replace('\n', ' ').take(140)).put("time", top.date).put("out", top.out)
                .put("unread", un).put("sub", line).put("kind", kindOf("t$k", top.addr, g)))
        }
        val lj = JSONArray(); for ((sub, n) in perLine) lj.put(JSONObject().put("sub", sub).put("unread", n))
        return JSONObject().put("threads", out).put("unread", unread).put("lines", lj)
    }

    /**
     * The last messages for the iPhone (the same tabs, filters and conversations there): newest first, as
     * [thread, address, name, text, time, out (0/1), SIM line, read (0/1), kind], and unread per line. It goes up
     * inside the account, locked with the link's password like everything else. Blocking.
     */
    fun export(ctx: Context, store: Store, max: Int = 400): JSONObject {
        val names = Names(ctx, store)
        val ls = subs(ctx)
        val all = rows(ctx, max)
        val lineOf = lines(all, ls)
        val kinds = HashMap<String, String>()
        all.groupBy { it.thread.toString() + "/" + lineOf(it) }.forEach { (k, g) -> kinds[k] = kindOf("x$k", g.first().addr, g) }
        val msgs = JSONArray()
        val perLine = LinkedHashMap<Int, Int>().apply { for (x in ls) put(x, 0) }
        for (r in all) {
            val line = lineOf(r)
            if (!r.out && !r.read) perLine[line] = (perLine[line] ?: 0) + 1
            msgs.put(JSONArray().put(r.thread).put(r.addr).put(names.of(r.addr) ?: "").put(r.body.take(600)).put(r.date)
                .put(if (r.out) 1 else 0).put(line).put(if (r.read) 1 else 0).put(kinds[r.thread.toString() + "/" + line] ?: "s"))
        }
        val lj = JSONArray(); for ((sub, n) in perLine) lj.put(JSONObject().put("sub", sub).put("unread", n))
        return JSONObject().put("lines", lj).put("msgs", msgs)
    }

    /** Unread messages per SIM line, line 1 first (the messages card on the main screen). */
    fun unreadByLine(ctx: Context): JSONArray {
        val lines = subs(ctx)
        val per = LinkedHashMap<Int, Int>().apply { for (x in lines) put(x, 0) }
        try {
            ctx.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.SUBSCRIPTION_ID), Telephony.Sms.READ + "=0", null, null)?.use { c ->
                while (c.moveToNext()) {
                    val sub = if (c.isNull(0)) -1 else c.getInt(0)
                    val line = if (sub in lines) sub else (lines.firstOrNull() ?: -1)
                    per[line] = (per[line] ?: 0) + 1
                }
            }
        } catch (_: Exception) { }
        val out = JSONArray(); for ((sub, n) in per) out.put(JSONObject().put("sub", sub).put("unread", n))
        return out
    }

    /**
     * One conversation, oldest first; marks it read. [threadId] <= 0: the conversation with [addr] (a new one if none).
     * [line] >= 0 with two lines: only that SIM line's messages (each line's tab has its own conversation). Blocking.
     */
    fun chat(ctx: Context, store: Store, threadId: Long, addr: String, line: Int = -1): JSONObject {
        var t = threadId
        if (t <= 0 && addr.isNotBlank()) t = try { Telephony.Threads.getOrCreateThreadId(ctx, addr) } catch (_: Exception) { -1L }
        var a = addr
        var sub = -1
        val rows = ArrayList<JSONObject>()
        val fails = failOf(ctx)
        val only = lineOnly(ctx, line)
        val keep: Set<Long>? = if (only != null && t > 0) threadLines(ctx, t, only.second).filter { it.line == line }.map { it.id }.toHashSet() else null
        val unreadIds = ArrayList<Long>()
        if (t > 0) try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.READ),
                Telephony.Sms.THREAD_ID + "=?", arrayOf(t.toString()), Telephony.Sms.DATE + " DESC")?.use { c ->
                while (c.moveToNext() && rows.size < 400) {
                    val type = c.getInt(4)
                    if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue
                    if (a.isBlank()) a = c.getString(1) ?: ""
                    if (keep != null && c.getLong(0) !in keep) continue
                    if (sub < 0 && !c.isNull(5)) sub = c.getInt(5)
                    if (c.getInt(6) == 0) unreadIds += c.getLong(0)
                    rows += JSONObject().put("id", c.getLong(0)).put("body", c.getString(2) ?: "").put("time", c.getLong(3))
                        .put("out", type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                        .put("err", if (type == Telephony.Sms.MESSAGE_TYPE_FAILED) fails.optString(c.getLong(0).toString()) else "")
                        .put("st", when (type) {
                            Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> 1
                            Telephony.Sms.MESSAGE_TYPE_FAILED -> 2
                            else -> 0
                        })
                }
            }
        } catch (_: Exception) { }
        val msgs = JSONArray()
        for (i in rows.indices.reversed()) msgs.put(rows[i])
        if (t > 0 && isDefault(ctx)) {
            if (keep != null) readIds(ctx, unreadIds)   // the other line's messages stay unread under their tab
            else try {
                ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, ContentValues().apply { put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1) },
                    Telephony.Sms.THREAD_ID + "=? AND " + Telephony.Sms.READ + "=0", arrayOf(t.toString()))
            } catch (_: Exception) { }
            cancelNote(ctx, t, a)
        }
        if (only != null) sub = line
        return JSONObject().put("id", if (t > 0) t.toString() else "").put("addr", a)
            .put("name", Names(ctx, store).of(a) ?: JSONObject.NULL).put("sub", if (valid(sub)) sub else pickSub(ctx, -1)).put("line", if (only != null) line else -1).put("subs", JSONArray(subs(ctx))).put("msgs", msgs).put("unread", unread(ctx))
    }

    /** Names for numbers: the phone's contacts if allowed, else the names the user gave in محافظي. */
    class Names(private val ctx: Context, store: Store) {
        private val learned: Map<String, String> = try { store.learned().names } catch (_: Exception) { emptyMap() }
        private val contacts = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        private val cache = HashMap<String, String?>()

        fun of(addr: String): String? {
            if (addr.isBlank()) return null
            if (cache.containsKey(addr)) return cache[addr]
            val n = contact(addr) ?: local(addr)
            cache[addr] = n
            return n
        }

        private fun local(a: String): String? {
            val d = a.filter { it.isDigit() }
            val eg = when {
                d.startsWith("0020") -> "0" + d.substring(4)
                d.startsWith("20") && d.length == 12 -> "0" + d.substring(2)
                else -> d
            }
            return learned[eg]?.takeIf { it.isNotBlank() } ?: learned[a]?.takeIf { it.isNotBlank() }
        }

        private fun contact(a: String): String? {
            if (!contacts || a.count { it.isDigit() } < 5) return null
            val now = SystemClock.elapsedRealtime()
            BOOK[a]?.let { if (now - it.second < BOOK_FOR) return it.first.ifEmpty { null } }
            val name = try {
                ctx.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(a)),
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
                }
            } catch (_: Exception) { return null }
            if (BOOK.size > 2000) BOOK.clear()
            BOOK[a] = Pair(name ?: "", now)
            return name
        }

        private companion object {
            /** Number → its name in the contacts ("" = none) and when it was looked up: one question per number, not per redraw. */
            val BOOK = ConcurrentHashMap<String, Pair<String, Long>>()
            const val BOOK_FOR = 10 * 60_000L
        }
    }
}

/**
 * Every SMS, first, because محافظي is the SMS app (SMS_DELIVER): saved in the inbox, a wallet SMS
 * sent to the iPhone, a notification for the rest. Android lets the SMS app run for this even when
 * the phone froze it, so this is what makes the iPhone hear about a transfer the moment it lands.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WatchService.saw("dlv")
        val got = SmsReceiver.split(context, intent)
        if (got.isEmpty()) return
        val app = context.applicationContext
        // the iPhone's wake-up SMS: fetch its transfer request now; it isn't a message to keep or show
        if (got.any { Remote.isWake(it.body) }) { WatchService.saw("wake"); Remote.ring(app) }
        val all = got.filter { !Remote.isWake(it.body) }
        if (all.isEmpty()) return
        val pending = goAsync()
        val wl = SmsSource.awake(app, "dlv", 90_000L)
        val done = CountDownLatch(1)
        Thread {
            try {
                val store = Store(app)
                // saved first, so nothing is lost whatever happens next, and on the screen before anything waits for the internet
                val threads = all.map { m -> try { SmsApp.saveIncoming(app, m) } catch (_: Exception) { -1L } }
                MainActivity.smsChanged()
                val isWallet = all.map { SmsSource.isWallet(it.sender, it.body) }
                // every SMS gets the messages notification (opens the conversation), the wallet ones too:
                // money in or out with the cashier sound, the rest with the phone's notification sound
                for (i in all.indices) try {
                    SmsApp.notify(app, store, all[i], threads[i], isWallet[i] && Notifier.isMoney(store, all[i].raw()))
                } catch (_: Exception) { }
                val wallet = all.filterIndexed { i, _ -> isWallet[i] }
                // the iPhone, then this phone's money notification and the screens
                if (wallet.isNotEmpty()) try { SmsSource.deliver(app, wallet.map { it.raw() }, "dlv", SmsReceiver.lagOf(wallet)) } catch (_: Exception) { }
                // «إشعارات الآيفون»: the other ones (a code, a person…), right after the wallet ones
                try { Relay.inbox(app) } catch (_: Exception) { }
                // the iPhone's messages tabs too (locked with the link's password like the rest)
                Sync.soon(app)
            } catch (_: Exception) {
            } finally {
                done.countDown()
                try { if (wl.isHeld) wl.release() } catch (_: Exception) { }
            }
        }.start()
        // the broadcast stays open while it sends (Android keeps the app running for it), but at most
        // 8 seconds, so the other apps' copy of the SMS isn't held up
        Thread { try { done.await(8, TimeUnit.SECONDS) } catch (_: Exception) { }; pending.finish() }.start()
        WatchService.start(app)
    }
}

/** «رد» and «اتقرت» on a message notification. */
class SmsReplyReceiver : BroadcastReceiver() {
    companion object {
        const val REPLY = "com.flashon.wallet.SMS_REPLY"
        const val READ = "com.flashon.wallet.SMS_READ"
        const val KEY = "reply"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val thread = intent.getLongExtra("thread", -1)
        val addr = intent.getStringExtra("addr") ?: return
        if (intent.action == READ) {
            val pending = goAsync()
            Thread { try { SmsApp.markRead(app, thread, addr); MainActivity.smsChanged() } catch (_: Exception) { } finally { pending.finish() } }.start()
            return
        }
        val text = android.app.RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY)?.toString()?.trim()
        if (text.isNullOrEmpty()) return
        val pending = goAsync()
        Thread {
            try {
                SmsApp.send(app, addr, text, intent.getIntExtra("sub", -1))
                SmsApp.markRead(app, thread, addr)
                MainActivity.smsChanged()
            } catch (_: Exception) {
            } finally { pending.finish() }
        }.start()
    }
}

/** MMS (pictures, video): needed to be the SMS app; محافظي only says one came. */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try { SmsApp.notifyMms(context) } catch (_: Exception) { }
    }
}

/** An SMS this app sent: sent or failed, shown in the conversation. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        val ok = resultCode == Activity.RESULT_OK
        val type = if (ok) Telephony.Sms.MESSAGE_TYPE_SENT else Telephony.Sms.MESSAGE_TYPE_FAILED
        try { context.contentResolver.update(uri, ContentValues().apply { put(Telephony.Sms.TYPE, type) }, null, null) } catch (_: Exception) { }
        // the phone's reason (result code / network error code), for the screen and the server log
        val why = if (ok) "ok" else "r" + resultCode + "/" + intent.getIntExtra("errorCode", -1)
        SmsApp.noteFail(context, if (ok) -1 else (uri.lastPathSegment?.toLongOrNull() ?: -1), why)
        MainActivity.smsChanged()
    }
}

/** "Reply with a message" when rejecting a call: needed to be the SMS app. */
class RespondService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val to = intent?.data?.schemeSpecificPart?.substringBefore('?')?.removePrefix("//") ?: ""
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        Thread {
            try { if (to.isNotBlank() && text.isNotBlank()) SmsApp.send(this, to, text, -1) } catch (_: Exception) { }
            stopSelf(startId)
        }.start()
        return START_NOT_STICKY
    }
}
