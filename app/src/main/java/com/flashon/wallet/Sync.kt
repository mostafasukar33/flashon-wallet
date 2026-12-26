package com.flashon.wallet

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * "Watch from another phone": the screen data is locked on this phone with a key made from the
 * user's password, then uploaded to w.flashoneg.com. The password never leaves the phone and is
 * not kept on it; the server only holds scrambled bytes and can't open them.
 * The link alone opens nothing: the other phone needs the password too.
 */
object Sync {
    const val HOST = "https://w.flashoneg.com"
    const val ROUNDS = 150_000          // same number in server/src/view.html
    private const val MIN_GAP = 8_000L
    private val LOCK = Any()
    private val rnd = SecureRandom()

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    fun unb64(s: String): ByteArray = Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    fun isOn(store: Store) = store.getStr("sync_key") != null

    /** 24 random bytes as text (the doorbell's one-time word). */
    fun randomWord(): String = b64(random(24))

    fun link(store: Store): String? {
        val id = store.getStr("sync_id") ?: return null
        val salt = store.getStr("sync_salt") ?: return null
        return "$HOST/v/$id.$salt"
    }

    fun state(store: Store): JSONObject = JSONObject()
        .put("on", isOn(store))
        .put("link", link(store) ?: JSONObject.NULL)
        .put("last", store.getLong("sync_ok"))
        .put("error", store.getStr("sync_err") ?: JSONObject.NULL)

    /** Key from the password (PBKDF2-SHA256), and the proof the other phone shows the server to download. */
    private fun keyOf(password: String, salt: ByteArray): ByteArray {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(PBEKeySpec(password.toCharArray(), salt, ROUNDS, 256)).encoded
    }
    private fun proofOf(key: ByteArray) = b64(sha(key + "sub".toByteArray()))

    /** Turns sharing on with a new link and password (the old link stops working). Blocking. */
    fun enable(ctx: Context, store: Store, password: String) {
        disable(store)
        val salt = random(16)
        val key = keyOf(password, salt)
        store.putStr("sync_id", b64(random(12)))
        store.putStr("sync_salt", b64(salt))
        store.putStr("sync_tok", b64(random(24)))
        store.putStr("sync_sub", proofOf(key))
        store.putStr("sync_hash", "")
        store.putStr("sync_key", b64(key))
        if (!pushNow(ctx, store, force = true)) again(ctx.applicationContext)
    }

    /** Turns sharing off and wipes everything on the server. Blocking. */
    fun disable(store: Store) {
        val id = store.getStr("sync_id")
        if (id != null) try { send("DELETE", "/api/s/$id", store, null) } catch (_: Exception) { }
        for (k in listOf("sync_id", "sync_salt", "sync_key", "sync_tok", "sync_sub", "sync_hash", "sync_err", "sync_pending")) store.remove(k)
        store.putLong("sync_ok", 0)
    }

    private fun send(method: String, path: String, store: Store, body: ByteArray?, extra: Map<String, String> = emptyMap(), type: String = "application/octet-stream", wait: Int = 15_000): Int =
        call(method, path, store, body, extra, read = false, type = type, wait = wait).first

    /** One request to the server as this phone (its upload token). Returns the code and, if [read], the answer. Blocking. */
    fun call(method: String, path: String, store: Store, body: ByteArray? = null, extra: Map<String, String> = emptyMap(), read: Boolean = true, type: String = "application/octet-stream", wait: Int = 15_000): Pair<Int, String> {
        val c = URL(HOST + path).openConnection() as HttpURLConnection
        for ((k, v) in extra) c.setRequestProperty(k, v)
        c.requestMethod = method
        c.connectTimeout = 10_000; c.readTimeout = wait
        c.setRequestProperty("Authorization", "Bearer " + (store.getStr("sync_tok") ?: ""))
        store.getStr("sync_sub")?.let { c.setRequestProperty("X-Sub", it) }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val text = if (read && code in 200..299) try { c.inputStream.bufferedReader().use { it.readText() } } catch (_: Exception) { "" } else ""
        c.disconnect()
        return Pair(code, text)
    }

    /** Bound into every request from the iPhone, so nothing locked for another use can pass for one (same in view.html). */
    val CMD_AAD = "flashon-cmd-v3".toByteArray(Charsets.US_ASCII)

    /** Opens what the iPhone locked with the same key (version 3 = a transfer request), or null if it isn't ours. */
    fun open(store: Store, version: Int, sealed: ByteArray): ByteArray? {
        if (sealed.size < 30 || sealed[0].toInt() != version) return null
        val key = unb64(store.getStr("sync_key") ?: return null)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 1, 12))
            if (version == 3) cipher.updateAAD(CMD_AAD)
            cipher.doFinal(sealed, 13, sealed.size - 13)
        } catch (_: Exception) { null }
    }

    /** Bound into the phone's state (version 4), so it can't pass for anything else (same in view.html). */
    val STAT_AAD = "flashon-stat-v1".toByteArray(Charsets.US_ASCII)

    /**
     * [version][iv 12][AES-GCM(data) + tag]. Version 1 = gzipped screen data, 2 = a notification, 3 = a request
     * from the iPhone, 4 = this phone's state («حالة الأندرويد»).
     */
    private fun seal(store: Store, version: Int, data: ByteArray, aad: ByteArray? = null): ByteArray {
        val key = unb64(store.getStr("sync_key") ?: throw IllegalStateException())
        val iv = random(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null) cipher.updateAAD(aad)
        val sealed = cipher.doFinal(data)
        return byteArrayOf(version.toByte()) + iv + sealed
    }

    /** How the last new SMS was caught (rcv/watch/box/open/job/boot) and how many seconds after it landed: only for the server log. */
    @Volatile var via = ""
    @Volatile var lag = 0L
    @Volatile var diag = ""
    /** Seconds from when the network sent the last new wallet SMS to when the app caught it (-1 = unknown). */
    @Volatile var smsc = -1L

    /** The phone's state for the server log (no numbers or messages): Android version, maker, battery saving, the watcher, notifications. */
    fun diagOf(ctx: Context): String {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        return "sdk=" + android.os.Build.VERSION.SDK_INT + ";maker=" + android.os.Build.MANUFACTURER.take(20) +
            ";bat=" + (if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) 1 else 0) +
            ";watch=" + (if (WatchService.running) 1 else 0) +
            ";notif=" + (if (nm.areNotificationsEnabled()) 1 else 0) +
            ";rsms=" + (if (ctx.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED) 1 else 0) +
            ";exact=" + (if (android.os.Build.VERSION.SDK_INT < 31 || ctx.getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms()) 1 else 0) +
            ";age=" + (if (WatchService.bornAt > 0) (System.currentTimeMillis() - WatchService.bornAt) / 1000 else -1) +
            ";seen=" + WatchService.seen.entries.joinToString(",") { it.key + ":" + (System.currentTimeMillis() - it.value) / 1000 + "x" + (WatchService.counts[it.key] ?: 0) } +
            Freeze.diag(Store(ctx)) + Freeze.notesDiag(ctx) +
            ";def=" + (if (SmsApp.isDefault(ctx)) 1 else 0) + ";smsch=" + SmsApp.channelLevel(ctx) + ";sl=" + smsc + ";se=" + (Store(ctx).getStr("sms_last") ?: "") +
            ";nl=" + (if (NoteListener.granted(ctx)) 1 else 0) + (if (NoteListener.connected) "c" else "") +
            ";acc=" + (when (Xfer.accState(ctx)) { "on" -> "1c"; "wait" -> "1w"; "stuck" -> "1"; else -> "0" }) + ";rx=" + (if (Xfer.remoteOn(Store(ctx))) 1 else 0) + Remote.diag() +
            (try { Relay.diag(ctx, Store(ctx)) } catch (_: Exception) { "" }) +
            (try { Tone.diag(ctx) } catch (_: Exception) { "" }) +
            ";snd=" + (if (ctx.checkSelfPermission(android.Manifest.permission.SEND_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED) 1 else 0) +
            ";v=" + try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode } catch (_: Exception) { 0 }
    }

    private const val PENDING_MAX_AGE = 6 * 60 * 60 * 1000L
    private val PENDING_LOCK = Any()

    /**
     * Sends the same notifications the phone shows to the other phone, the moment the SMS arrives.
     * With no internet they wait on the phone and go out by themselves when it's back. Blocking.
     */
    fun notify(ctx: Context, store: Store, msgs: List<Notifier.Msg>) {
        if (!isOn(store) || msgs.isEmpty()) return
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        for (m in msgs) arr.put(msgJson(m))
        if (!sendPush(store, arr)) {
            synchronized(PENDING_LOCK) {
                val q = pending(store)
                for (i in 0 until arr.length()) q.put(arr.getJSONObject(i).put("at", now))
                store.putStr("sync_pending", q.toString())
            }
            PushRetry.schedule(ctx)
        }
    }

    private fun msgJson(m: Notifier.Msg): JSONObject = JSONObject().put("title", m.title).put("body", m.text).put("tag", m.tag).put("cash", m.cash).apply {
        m.group?.let { put("group", it) }; m.level?.let { put("level", it) }; m.copy?.let { put("copy", it) }; m.url?.let { put("url", it) }; if (m.page) put("page", true)
    }

    private fun pending(store: Store): JSONArray = try { JSONArray(store.getStr("sync_pending") ?: "[]") } catch (_: Exception) { JSONArray() }

    /** Sends what waited for the internet. Returns false if it should be tried again later. Blocking. */
    fun flushPending(store: Store): Boolean = synchronized(PENDING_LOCK) {
        if (!isOn(store)) { store.remove("sync_pending"); return true }
        val q = pending(store)
        val now = System.currentTimeMillis()
        val keep = JSONArray()
        for (i in 0 until q.length()) { val o = q.getJSONObject(i); if (now - o.optLong("at") < PENDING_MAX_AGE) keep.put(o) }
        if (keep.length() == 0) { store.remove("sync_pending"); return true }
        // the last 10 is enough; the full list is on the screen anyway
        val send = JSONArray(); for (i in maxOf(0, keep.length() - 10) until keep.length()) send.put(keep.getJSONObject(i))
        if (!sendPush(store, send)) { store.putStr("sync_pending", keep.toString()); return false }
        store.remove("sync_pending")
        return true
    }

    private fun sendPush(store: Store, arr: JSONArray): Boolean {
        val id = store.getStr("sync_id") ?: return true
        return try {
            // the same notifications twice, both locked here: for the iPhone page (web push), and for Bark
            // (the iPhone app with the cashier sound) if the iPhone turned it on; the server sends one of them
            val body = JSONObject().put("w", b64(seal(store, 2, arr.toString().toByteArray(Charsets.UTF_8)))).put("b", barkItems(store, arr))
            // all of them answers to the iPhone's page (a transfer that didn't go…): the page's notification before Bark's
            if ((0 until arr.length()).all { arr.optJSONObject(it)?.optBoolean("page") == true }) body.put("p", 1)
            val code = send("POST", "/api/s/$id/push", store, body.toString().toByteArray(Charsets.UTF_8),
                mapOf("X-Via" to via.ifBlank { "retry" }, "X-Lag" to lag.toString(), "X-Diag" to diag), "application/json")
            code in 200..299 || code == 400 || code == 403 || code == 404   // those won't get better by retrying
        } catch (_: Exception) { false }
    }

    /**
     * «ابعت إشعار تجربة للآيفون»: a sample money notification, the same way the real ones go (locked here, Bark first),
     * but sent now or not at all: it never waits for the internet. Returns who took it: "bark", "page" (the page's own
     * notification), "none" (no iPhone took it), "off" (no link), "gone" (the server doesn't know the link),
     * "net" or "err <code>". Blocking.
     */
    fun testPush(store: Store): String {
        val id = store.getStr("sync_id")
        if (id == null || !isOn(store)) return "off"
        val now = System.currentTimeMillis()
        val at = java.text.SimpleDateFormat("h:mm:ss", java.util.Locale.US).format(java.util.Date(now))
        val arr = JSONArray().put(msgJson(Notifier.Msg("💰 تجربة من الأندرويد", "الإشعارات بتوصل للآيفون ✓ اتبعت الساعة $at", "test-$now", true)))
        return try {
            val body = JSONObject().put("w", b64(seal(store, 2, arr.toString().toByteArray(Charsets.UTF_8)))).put("b", barkItems(store, arr))
            val (code, text) = call("POST", "/api/s/$id/push", store, body.toString().toByteArray(Charsets.UTF_8), mapOf("X-Via" to "test"), type = "application/json")
            val r = if (code in 200..299) try { JSONObject(text) } catch (_: Exception) { JSONObject() } else null
            when {
                r == null -> if (code == 404) "gone" else "err $code"
                r.optBoolean("bark") -> "bark"
                r.optInt("sent") > 0 -> "page"
                else -> "none"
            }
        } catch (_: java.io.IOException) { "net" }
    }

    /* ---------- Bark: notifications on the iPhone with a sound (the cashier one for money) ----------
     * Bark is a free, open-source iPhone app for notifications like these. Each one is locked here with
     * AES-256-GCM, the way Bark opens them (its "Encryption Settings": AES256, GCM), with a key made from
     * the link's key, so the iPhone page makes the same one to show it once. Bark's server and Apple
     * only pass locked bytes along: the title, the text and the sound are all inside. */
    private const val BARK_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"   // same in view.html
    const val BARK_CASH = "paymentsuccess"   // Bark's own payment sound

    /** The 32-letter key typed in Bark (same as view.html: HMAC-SHA256(link key, "flashon-bark-v1") as letters). */
    fun barkKey(store: Store): String? {
        val key = unb64(store.getStr("sync_key") ?: return null)
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val d = mac.doFinal("flashon-bark-v1".toByteArray(Charsets.US_ASCII))
        return String(CharArray(32) { BARK_CHARS[(d[it].toInt() and 0xff) % BARK_CHARS.length] })
    }

    /** One notification locked for Bark: {c: base64(AES-GCM + tag), i: the 12-letter IV}. */
    fun barkSeal(key: String, plain: String): JSONObject {
        val iv = String(CharArray(12) { BARK_CHARS[rnd.nextInt(BARK_CHARS.length)] })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "AES"), GCMParameterSpec(128, iv.toByteArray(Charsets.US_ASCII)))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject().put("c", Base64.encodeToString(ct, Base64.NO_WRAP)).put("i", iv)
    }

    private fun barkItems(store: Store, arr: JSONArray): JSONArray {
        val out = JSONArray()
        val key = try { barkKey(store) } catch (_: Exception) { null } ?: return out
        for (i in 0 until minOf(arr.length(), 10)) {
            val m = arr.optJSONObject(i) ?: continue
            val o = JSONObject().put("title", m.optString("title")).put("body", m.optString("body"))
                .put("group", m.optString("group").ifBlank { "محافظي" }).put("level", m.optString("level").ifBlank { "timeSensitive" })
            if (m.optBoolean("cash")) o.put("sound", BARK_CASH)
            // a code: Bark's «Copy» on the notification (hold it down) copies it; a call: tapping it calls back from the iPhone
            m.optString("copy").takeIf { it.isNotBlank() }?.let { o.put("copy", it) }
            m.optString("url").takeIf { it.isNotBlank() }?.let { o.put("url", it) }
            try { out.put(barkSeal(key, o.toString())) } catch (_: Exception) { }
        }
        return out
    }

    /**
     * «حالة الأندرويد»: this phone's state, locked, for the iPhone; and the "off the internet" notification, locked
     * now, that the server sends if it hears nothing for 15 minutes (null = that alert is off). Returns the server's
     * answer ({back: when it told the iPhone the phone was gone, cmds: requests waiting}), or null. Blocking.
     */
    fun stat(ctx: Context, store: Store, state: JSONObject, off: Notifier.Msg?): JSONObject? {
        val id = store.getStr("sync_id") ?: return null
        if (!isOn(store)) return null
        val body = JSONObject().put("s", b64(seal(store, 4, state.toString().toByteArray(Charsets.UTF_8), STAT_AAD)))
        if (off != null) {
            val arr = JSONArray().put(msgJson(off))
            body.put("w", b64(seal(store, 2, arr.toString().toByteArray(Charsets.UTF_8)))).put("b", barkItems(store, arr))
        }
        val r = call("POST", "/api/s/$id/stat", store, body.toString().toByteArray(Charsets.UTF_8), emptyMap(), read = true, type = "application/json")
        return if (r.first in 200..299) try { JSONObject(r.second) } catch (_: Exception) { JSONObject() } else null
    }

    // ---------- the upload ----------

    /** Every upload runs here, one at a time. */
    private val up = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "upload") }
    private val queued = AtomicBoolean(false)
    @Volatile private var fails = 0

    /**
     * The account changed: it goes up in the background, only if something in it is really different. One upload at a
     * time, and however many changes come while one is on its way, a single one follows it. Never holds the caller: each
     * change used to start its own upload, and on a slow internet they waited behind each other and the screens with them.
     */
    fun soon(ctx: Context) {
        val app = ctx.applicationContext
        val store = Store(app)
        if (!isOn(store) || !queued.compareAndSet(false, true)) return   // the one that's waiting will see this change too
        val gap = (MIN_GAP - (System.currentTimeMillis() - store.getLong("sync_try"))).coerceIn(0L, MIN_GAP)
        run(app, gap)
    }

    private fun run(app: Context, delay: Long) {
        val wl = SmsSource.awake(app, "upload", delay + 100_000L)
        up.schedule({
            queued.set(false)   // a change from here on needs one more
            try {
                if (pushNow(app, Store(app))) fails = 0 else again(app)
            } catch (_: Throwable) {
            } finally { try { if (wl.isHeld) wl.release() } catch (_: Exception) { } }
        }, delay, TimeUnit.MILLISECONDS)
    }

    /** It didn't go: twice more in the next minute, then Android wakes the app for it when there's internet ([PushRetry]). */
    private fun again(app: Context) {
        fails++
        PushRetry.schedule(app)
        if (fails <= 2 && queued.compareAndSet(false, true)) run(app, 20_000L * fails)
    }

    /** The internet is back, or some minutes passed: what didn't go up goes now. */
    fun retry(ctx: Context) { if (Store(ctx).getStr("sync_err") != null) { fails = 0; soon(ctx) } }

    /** Uploads now if something changed. False = it should be tried again (no internet). Blocking. */
    fun pushIfOn(ctx: Context, store: Store): Boolean = !isOn(store) || pushNow(ctx, store)

    /** True = done (sent, or nothing new, or the server refused it for good), false = the internet let it down. */
    private fun pushNow(ctx: Context, store: Store, force: Boolean = false): Boolean = synchronized(LOCK) {
        val id = store.getStr("sync_id") ?: return true
        if (!isOn(store)) return true
        try {
            val o = JSONObject(DataJson.build(ctx, store))
            // the other phone only looks: drop what belongs to this phone alone
            for (k in listOf("sync", "update", "batteryOk", "watch", "notifOk", "hold", "notes", "smsApp", "listen")) o.remove(k)
            // transfers: the iPhone needs the wallets, whether this phone is ready (and what's missing), and the list; not the code or the permissions
            o.optJSONObject("xfer")?.let { x -> for (k in listOf("perm", "phone", "acc", "code", "def", "line", "lk", "sec")) x.remove(k) }
            // full message text, so opening a transaction there shows the SMS too
            val ids = HashSet<String>()
            val txs = o.optJSONArray("txs")
            if (txs != null) for (i in 0 until txs.length()) ids.add(txs.getJSONObject(i).optString("id"))
            val bodies = JSONObject()
            for (s in store.allSms()) if (s.id in ids) bodies.put(s.id, s.body)
            o.put("bodies", bodies)
            // the messages (tabs per line) to read on the iPhone too, when «محافظي» is the SMS app
            if (SmsApp.isDefault(ctx)) try { o.put("sms", SmsApp.export(ctx, store)) } catch (_: Exception) { }
            val plain = o.toString()

            val hash = b64(sha(plain.toByteArray(Charsets.UTF_8)))
            if (!force && hash == store.getStr("sync_hash")) { store.remove("sync_err"); return true }
            store.putLong("sync_try", System.currentTimeMillis())

            val wrapped = JSONObject().put("t", System.currentTimeMillis()).put("data", o).toString()
            val gz = ByteArrayOutputStream().also { bo -> GZIPOutputStream(bo).use { it.write(wrapped.toByteArray(Charsets.UTF_8)) } }.toByteArray()
            // the answer comes only after all of it went up: on a weak network 60 KB took longer than the usual 15 seconds,
            // and the iPhone stayed on the old account
            val code = send("PUT", "/api/s/$id", store, seal(store, 1, gz), mapOf("X-Diag" to try { diagOf(ctx) } catch (_: Exception) { "" }), wait = 75_000)
            if (code in 200..299) {
                store.putStr("sync_hash", hash)
                store.putLong("sync_ok", System.currentTimeMillis())
                store.remove("sync_err")
                return true
            }
            store.putStr("sync_err", "السيرفر رد بـ $code")
            return code in 400..499 && code != 408 && code != 429
        } catch (e: Exception) {
            store.putStr("sync_err", "مفيش نت")
            return false
        }
    }
}
