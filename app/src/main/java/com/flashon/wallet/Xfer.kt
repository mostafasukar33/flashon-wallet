package com.flashon.wallet

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.flashon.wallet.core.Parser
import com.flashon.wallet.core.QuietFlow
import com.flashon.wallet.core.RawSms
import com.flashon.wallet.core.Ussd
import com.flashon.wallet.core.Wallet
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.security.SecureRandom

/**
 * Sends money from Vodafone Cash by its code (*9*7*number*amount#), from this phone's screen or asked
 * from the iPhone. The phone dials the code on the wallet's own SIM, and [UssdService] (Android's
 * accessibility, turned on once by the user) reads each screen Vodafone answers with and does what a
 * person would: types the PIN when asked, confirms only a screen that names the same number, and reads
 * the answer, which goes back to the iPhone. The rules for each screen are in [Ussd] (tested on the PC).
 *
 * The PIN is never saved: it's typed into Vodafone's PIN screen once and wiped from memory. One transfer
 * at a time; a transfer that gets no answer in 75 seconds is called off.
 */
object Xfer {
    private const val CH = "xfer"
    private const val NOTE = 7100
    private const val TIMEOUT = 75_000L
    /** While a transfer runs the screen is also read this often, in case Android's event for a new one never came. */
    private const val LOOK_EVERY = 2_000L
    /** How long the lock gets to open after its PIN was typed (a slow phone needs more than a moment). */
    private const val UNLOCK_WAIT = 12_000L
    /** How long a transfer waits for a phone locked with a password to be opened, before anything is dialed. */
    private const val LOCK_WAIT = 2 * 60_000L
    /** How long a transfer from the iPhone that went through waits for Vodafone's SMS before telling it by itself. */
    private const val SMS_WAIT = 90_000L
    /** How long it waits for each of Vodafone's answers when it talks with no screen. */
    private const val QUIET_WAIT = 40_000L
    private const val KEEP = 20
    private val main = Handler(Looper.getMainLooper())
    private val rnd = SecureRandom()

    class Job(val id: String, val to: String, val amount: Long, pin: String, val code: String, val sub: Int, val from: String, val account: String) {
        private var pin: CharArray? = pin.toCharArray()
        val startedAt = System.currentTimeMillis()
        @Volatile var pinSent = false
        @Volatile var confirmSent = false
        @Volatile var dialed = false
        @Volatile var timed = false
        /** Waiting for the phone locked with a password to be opened before dialing. */
        @Volatile var waitOpen = false
        /** The saved lock PIN was typed on the lock screen for it (once per transfer). */
        @Volatile var unlockTried = false
        /** The app opened the lock itself for it: the phone is locked again when the transfer is over. */
        @Volatile var relock = false
        /** Times it looked for the lock screen's keys again after finding none (nothing typed, so it's safe). */
        @Volatile var unlockLooks = 0
        @Volatile var seen = false
        @Volatile var done = false
        /** Talking to Vodafone with no screen ([Quiet]): the phone is locked with a password. */
        @Volatile var quiet = false
        /** The SIM it talks on, and which answer it waits for (an older one, or its timeout, is dropped). */
        @Volatile var qSub = -1
        @Volatile var qGen = 0
        /** The talk with no screen, page by page, and the last string sent in it. */
        @Volatile var flow: QuietFlow? = null
        @Volatile var qLast = ""
        /** Why the talk with no screen didn't go (or didn't start), told to the iPhone right away. */
        @Volatile var qWhy = ""
        /** Times the code went again with no screen after a network hiccup. */
        @Volatile var qRetries = 0
        @Volatile var last = ""
        @Volatile var lastNote = ""
        /** The pages already read of a message Vodafone cut in pages ("… 0:مزيد"), and how many. */
        val pages = StringBuilder()
        @Volatile var more = 0
        @Volatile var retries = 0
        /** Questions already answered: the same one coming as a screen and as a notification is answered once. */
        private val answered = HashSet<String>()
        @Synchronized fun claim(text: String): Boolean = answered.add(text.replace(Regex("\\s+"), " ").trim())
        /** What Vodafone showed and what the app did, for the list (never the PIN). */
        val trace = java.util.Collections.synchronizedList(ArrayList<String>())
        fun log(s: String) { trace.add(s.replace(Regex("\\s+"), " ").trim().take(220)); if (trace.size > 12) trace.removeAt(0) }
        /** The PIN, once: it's gone from memory right after. */
        fun takePin(): String? { val p = pin ?: return null; pin = null; val s = String(p); p.fill('0'); return s }
        fun wipe() { pin?.fill('0'); pin = null }
    }

    @Volatile var job: Job? = null
        private set

    fun newId(): String = ByteArray(9).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    // ---------- is everything allowed ----------

    fun callPerm(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
    fun phonePerm(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun accComponent(ctx: Context) = ComponentName(ctx, UssdService::class.java)

    /** Is «التحويل التلقائي» switched on in Android's accessibility settings (it may still not be running, see [accState]). */
    private fun accListed(ctx: Context): Boolean = try {
        (Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
            .split(':').any { ComponentName.unflattenFromString(it) == accComponent(ctx) }
    } catch (_: Exception) { false }

    /** Android needs a few seconds to bring the service back after the app starts. */
    private const val ACC_GRACE = 20_000L

    /**
     * «التحويل التلقائي» right now: "on" = running, "wait" = the app just started and Android is bringing it back,
     * "stuck" = the switch is on but it isn't running (off and on again fixes it), "off" = the switch is off.
     */
    fun accState(ctx: Context): String = when {
        UssdService.on -> "on"
        !accListed(ctx) -> "off"
        SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < ACC_GRACE -> "wait"
        else -> "stuck"
    }

    /** Running, waiting a few seconds for Android to bring it back if the app just woke up. Not from the main thread. */
    private fun accReady(ctx: Context): Boolean {
        if (UssdService.on) return true
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val until = SystemClock.elapsedRealtime() + 10_000L
        while (accListed(ctx) && SystemClock.elapsedRealtime() < until) {
            try { Thread.sleep(250) } catch (_: InterruptedException) { return UssdService.on }
            if (UssdService.on) return true
        }
        return false
    }

    /** Why it can't type for the user, in words, with what to do about it. */
    private fun accWhy(ctx: Context): String = if (accListed(ctx))
        "«التحويل التلقائي» مفتوح على الأندرويد بس واقف. اقفله وافتحه تاني من إمكانية الوصول"
    else "«التحويل التلقائي» مقفول على الأندرويد. افتحه من إمكانية الوصول (الأندرويد بيقفله لوحده لما «محافظي» يتقفل بالقوة، وده بيحصل من «إغلاق الكل» على بعض الموبايلات)"

    fun remoteOn(store: Store) = store.getLong("xfer_remote") == 1L
    fun template(store: Store) = store.getStr("xfer_code")?.takeIf { it.isNotBlank() } ?: Ussd.DEFAULT_VF

    /**
     * For the screens. The iPhone gets it too, without what only this phone needs (see Sync):
     * ready = this phone can run a transfer by itself right now.
     */
    fun json(ctx: Context, store: Store, ledger: com.flashon.wallet.core.Ledger? = null): JSONObject {
        val led = ledger ?: store.ledger()
        val accs = JSONArray()
        // each Vodafone Cash wallet with its SIM line ("1", "2"), line 1 first: the transfer screen picks one
        for (a in vfAccounts(led)) {
            val n = led.now(a)
            accs.put(JSONObject().put("w", a.key).put("label", led.accountLabel(a)).put("own", n.ownNumber ?: JSONObject.NULL)
                .put("n", if (a.line.isBlank()) "" else led.lineNumber(a.line))
                .put("can", n.canSendNow).put("bal", n.balance ?: JSONObject.NULL))
        }
        val j = job
        val perm = callPerm(ctx) && phonePerm(ctx)
        val st = accState(ctx)
        val acc = st == "on" || st == "wait"
        return JSONObject().put("perm", perm).put("phone", phonePerm(ctx)).put("acc", acc).put("ready", perm && acc)
            // what exactly is missing ("" = nothing), so the screens name it instead of "needs setup"; lost = it was on before
            .put("need", if (!perm) "perm" else if (!acc) st else "").put("lost", !acc && AccWatch.was(store))
            .put("remote", remoteOn(store)).put("code", template(store)).put("def", Ussd.DEFAULT_VF)
            .put("lk", Unlock.state(ctx)).put("sec", Unlock.secure(ctx))
            .put("xq", quietState(store)).put("xqOn", quietOn(store))
            .put("xqReady", Quiet.ready()).put("xqErr", Quiet.why).put("xqWhy", store.getStr("xq_why") ?: "")
            // for the iPhone: a locked Android waits to be opened
            .put("hold", Unlock.secure(ctx) && !Unlock.has(ctx) && !(quietOn(store) && quietState(store) != "bad"))
            .put("lkBad", Unlock.state(ctx) == "bad")   // …because the saved one was typed and the phone stayed locked, so it was dropped
            .put("busy", j != null && !j.done).put("line", Remote.state).put("smsApp", SmsApp.isDefault(ctx)).put("accounts", accs).put("list", history(store))
    }

    private fun vfAccounts(led: com.flashon.wallet.core.Ledger) =
        led.accounts.filter { it.wallet == Wallet.VODAFONE }.sortedWith(compareBy(com.flashon.wallet.core.LINE_ORDER) { it.line })

    // ---------- the last transfers ----------

    private val HLOCK = Any()
    fun history(store: Store): JSONArray = try { JSONArray(store.getStr("xfers") ?: "[]") } catch (_: Exception) { JSONArray() }

    /** Adds or updates one transfer in the list (newest first). */
    fun record(store: Store, id: String, f: JSONObject) = synchronized(HLOCK) {
        val old = history(store)
        val out = JSONArray()
        var cur: JSONObject? = null
        for (i in 0 until old.length()) { val o = old.getJSONObject(i); if (o.optString("id") == id) cur = o }
        val o = cur ?: JSONObject().put("id", id).put("at", System.currentTimeMillis())
        for (k in f.keys()) o.put(k, f.get(k))
        o.put("up", System.currentTimeMillis())
        out.put(o)
        for (i in 0 until old.length()) { val x = old.getJSONObject(i); if (x.optString("id") != id && out.length() < KEEP) out.put(x) }
        store.putStr("xfers", out.toString())
    }

    /**
     * «محافظي» was closed in the middle of a transfer (by force, or by the phone): nothing was left to write how it
     * ended, and it stayed "transferring…" in the list. Nobody saw the end, so that's what it says now, until
     * Vodafone's SMS settles it ([matchSms]). Called when the app's process starts. Blocking.
     */
    fun recover(ctx: Context) {
        val app = ctx.applicationContext
        val store = Store(app)
        val left = ArrayList<JSONObject>()
        val why = "«محافظي» اتقفل في نص التحويل ده، فمش معروف كمل ولا لأ. شوف رسالة فودافون أو الرصيد قبل ما تحوّل تاني"
        synchronized(HLOCK) {
            val h = history(store)
            for (i in 0 until h.length()) h.getJSONObject(i).let { if (it.optString("st") == "run" && it.optString("id") != job?.id) left += it }
            for (x in left) record(store, x.optString("id"), JSONObject().put("st", "unsure").put("msg", why))
        }
        if (left.isEmpty()) return
        for (x in left) if (x.optString("from") == "iphone" && System.currentTimeMillis() - x.optLong("at") < 24 * 60 * 60_000L)
            tellIphone(app, store, "تحويل ${Notifier.fmt(x.optDouble("a", 0.0))} ج لـ ${x.optString("to")}: شوف ردّ فودافون", why, x.optString("id"))
        refresh(app)
    }

    // ---------- the proof: Vodafone's SMS for it ----------

    /**
     * A new Vodafone Cash SMS that is a transfer this app made (same amount, same number, a few minutes after):
     * linked to it, so the list says "confirmed by Vodafone's SMS" and the receipt opens from it. The iPhone gets
     * the SMS text itself as the notification, in place of the earlier "✓" one (same tag).
     */
    /**
     * Links each new SMS that proves an app transfer to it. A transfer asked from the iPhone gets its one notification
     * there now: Vodafone's own words (what moved, the fees, the balance, the time, the number), with the cashier sound.
     * Returns the SMS that got it, so the usual "−10 ج" one for the same SMS doesn't go too (it was three in a row).
     */
    fun matchSms(ctx: Context, store: Store, fresh: List<RawSms>): Set<String> {
        if (history(store).length() == 0) return emptySet()
        val told = HashSet<String>()
        for (raw in fresh) {
            val p = Parser.parse(raw) ?: continue
            val list = history(store)
            for (i in 0 until list.length()) {
                val x = list.getJSONObject(i)
                if (x.has("sms") || !Ussd.proves(p, x.optString("to"), x.optDouble("a", -1.0), x.optLong("at"))) continue
                val a = p.amount ?: continue
                val to = x.optString("to")
                record(store, x.optString("id"), JSONObject().put("sms", raw.id).put("st", "ok").put("ref", p.txId ?: ""))
                if (x.optString("from") == "iphone" && Sync.isOn(store)) {
                    val who = store.learned().names[to]?.takeIf { it.isNotBlank() }?.let { "$it ($to)" } ?: to
                    try { Sync.notify(ctx, store, listOf(Notifier.Msg("✓ اتحوّل ${Notifier.fmt(a)} ج لـ $who", Ussd.smsCore(raw.body), "x" + x.optString("id"), true))); told += raw.id } catch (_: Exception) { }
                }
                break
            }
        }
        return told
    }

    /** Vodafone's SMS was already linked to this transfer. */
    private fun proven(store: Store, id: String): Boolean {
        val h = history(store)
        return (0 until h.length()).any { h.getJSONObject(it).let { o -> o.optString("id") == id && o.has("sms") } }
    }

    // ---------- starting one ----------

    /**
     * Starts a transfer. Returns null when it started, or why it can't (said to the user as it is).
     * A transfer that can't start is in the list too, so the iPhone sees why.
     */
    fun start(ctx: Context, toRaw: String, amountRaw: String, pin: String, account: String, from: String, id: String): String? {
        val app = ctx.applicationContext
        val store = Store(app)
        val to = Ussd.mobile(toRaw)
        val amount = Ussd.amount(amountRaw)
        // which wallet: the one picked (by its line); with one Vodafone Cash wallet, that one
        val accs = try { vfAccounts(store.ledger()).map { it.key } } catch (_: Exception) { emptyList() }
        val acct = if (account in accs) account else if (accs.size == 1) accs[0] else null
        val line = acct?.removePrefix(Wallet.VODAFONE.key) ?: ""
        val sub = if (acct != null && phonePerm(app)) subFor(app, store, acct) else -1
        val why = when {
            to == null -> "الرقم مش رقم موبايل مصري صح"
            amount == null -> "المبلغ لازم يكون جنيهات صحيحة من 1 لـ ${Notifier.fmt(Ussd.MAX_AMOUNT.toDouble())}"
            !Ussd.pinOk(pin) -> "الرقم السري لازم يكون أرقام بس"
            !callPerm(app) -> "«محافظي» محتاج إذن المكالمات على الأندرويد علشان يطلب الكود"
            !phonePerm(app) -> "«محافظي» محتاج إذن الهاتف على الأندرويد علشان يختار خط المحفظة"
            !accReady(app) -> accWhy(app)
            acct == null -> if (accs.isEmpty()) "مفيش محفظة فودافون كاش على الموبايل ده" else "اختار الخط اللي هتحوّل منه"
            line.isNotBlank() && sub < 0 -> "مش لاقي شريحة المحفظة دي في الموبايل دلوقتي، فمش هحوّل من خط تاني"
            Ussd.code(template(store), to, amount) == null -> "كود التحويل في الإعدادات مش مظبوط"
            else -> null
        }
        val base = JSONObject().put("to", to ?: toRaw.take(20)).put("a", amount ?: (amountRaw.toLongOrNull() ?: 0)).put("from", from).put("w", acct ?: account)
        if (why != null) { finishEarly(app, store, id, base, why); return why }
        val code = Ussd.code(template(store), to!!, amount!!)!!
        val j: Job
        synchronized(this) {
            val cur = job
            if (cur != null && !cur.done) {
                if (System.currentTimeMillis() - cur.startedAt < LOCK_WAIT + TIMEOUT + 4 * 60_000L + 4 * QUIET_WAIT + 10_000L) {
                    val w = "فيه تحويل شغال دلوقتي، استنى يخلص"
                    finishEarly(app, store, id, base, w); return w
                }
                cur.done = true; cur.wipe()
            }
            j = Job(id, to, amount, pin, code, sub, from, acct!!)
            job = j
        }
        record(store, id, base.put("st", "run").put("msg", ""))
        j.log(lockState(app))
        note(app, "⏳ بيحوّل ${Notifier.fmt(amount.toDouble())} ج لـ $to", if (from == "iphone") "طلب من الآيفون" else "من «محافظي»", true)
        refresh(app)
        main.post { if (job === j && !j.done) withScreen(app, j) }
        return null
    }

    /**
     * Our screen (wakes the phone, covers the lock), it dials, and [onScreen] answers Vodafone's screens.
     * Vodafone's PIN question only works on its own screen: an answer put in the code itself ("*9*7*N*A*PIN#",
     * sent with no screen by TelephonyManager.sendUssdRequest) came back "عفوا الرقم الذي ادخالته غير صحيح …", for
     * a "0" and for the PIN alike. And on a phone locked with a password (Infinix) Vodafone's screen stays behind
     * the lock. So then nothing is dialed until the phone is opened: our screen asks for it (fingerprint or
     * password), and the code goes out the moment it's open; [LOCK_WAIT] with no opening = nothing was sent.
     * Before that, a phone locked with a password first tries the talk with no screen at all ([quietStart]).
     */
    private fun withScreen(app: Context, j: Job) {
        // locked with a password: first with no screen at all, then (if this phone or Vodafone won't) the screen
        if (secureLocked(app) && quietStart(app, j)) return
        screenWay(app, j)
    }

    private fun screenWay(app: Context, j: Job) {
        UssdService.watch(true)
        try {
            app.startActivity(Intent(app, XferActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        } catch (_: Exception) { }
        if (secureLocked(app)) {
            j.waitOpen = true
            j.log("مستني الموبايل يتفتح علشان يطلب الكود (فودافون بتسأل عن الرقم السري في شاشتها بس)")
            val auto = Unlock.has(app)
            val why = if (j.qWhy.isNotBlank()) "ماقدرش يحوّل من غير شاشة: ${j.qWhy}. " else ""
            val msg = why + if (auto) "بيفتح قفل شاشة الأندرويد لوحده، ولسه مفيش حاجة اتبعتت لفودافون" else "مستني قفل شاشة الأندرويد يتفتح (بصمة أو باسورد)، ولسه مفيش حاجة اتبعتت لفودافون"
            // the steps so far go to the iPhone now (not only at the end), so it sees why it waits
            val steps = JSONArray(synchronized(j.trace) { j.trace.toList() })
            Thread { record(Store(app), j.id, JSONObject().put("msg", msg).put("trace", steps)); refresh(app) }.start()
            if (j.from == "iphone" && !auto) tellIphone(app, Store(app), "⏳ التحويل مستني تفتح الأندرويد", why + "الأندرويد مقفول بباسورد. أول ما يتفتح التحويل هيكمل لوحده.", j.id)
            waitOpen(app, j, System.currentTimeMillis())
            // our screen asks Android for the lock screen first, then the saved lock PIN is typed on it
            if (auto) main.postDelayed({ autoUnlock(app, j) }, 1800)
            return
        }
        j.log("بيطلب الكود بالشاشة")
        main.postDelayed({ if (job === j && !j.dialed) dial(app, j) }, 2500)
    }

    // ---------- with no screen: the phone locked with a password ----------

    /**
     * "bad" = Vodafone didn't take a value typed with "#" (or the PIN with it): not again until the switch is turned
     * off and on; "ok" = Vodafone took the number with "#" on this phone; "" = not known yet.
     */
    fun quietState(store: Store): String = when {
        store.getStr("xq") == "bad" -> "bad"
        store.getStr("xqh") == "ok" -> "ok"
        else -> ""
    }
    fun quietOn(store: Store) = store.getLong("xq_off") != 1L

    /** Turned on again from the settings: tried anew, even after a "bad". */
    fun setQuiet(store: Store, on: Boolean) {
        store.putLong("xq_off", if (on) 0 else 1)
        if (on) { store.putStr("xq", ""); store.putStr("xq_why", ""); store.putStr("xqh", "") }
    }

    private fun quietBad(store: Store, why: String) { store.putStr("xq", "bad"); store.putStr("xq_why", why.take(300)) }

    /** Starts talking to Vodafone with no screen; false = it can't here (nothing was sent), the screen way goes on. */
    private fun quietStart(app: Context, j: Job): Boolean {
        val store = Store(app)
        if (!quietOn(store)) { j.qWhy = "مفتاح «حوّل والأندرويد مقفول» مقفول في الإعدادات ← التحويل"; j.log(j.qWhy); return false }
        if (quietState(store) == "bad") { j.qWhy = "فودافون مقبلتهاش قبل كده على الموبايل ده"; j.log(j.qWhy); return false }
        val sub = quietSub(app, j)
        if (sub == null) { j.qWhy = "مقدرش يختار خط المحفظة"; j.log(j.qWhy); return false }
        if (!Quiet.ready()) { j.qWhy = "الموبايل ده مش سامح يكلّم فودافون في الخلفية (${Quiet.why})"; j.log(j.qWhy); return false }
        val flow = QuietFlow(j.to, j.amount, quietState(store) == "ok")
        j.quiet = true; j.qSub = sub; j.flow = flow
        Thread { record(store, j.id, JSONObject().put("msg", "الأندرويد مقفول، فبيكلّم فودافون من غير شاشة")); refresh(app) }.start()
        if (!qSend(app, j, flow.first(), "طلب ${flow.first()} من غير شاشة")) qOff(app, j, "مقدرش يطلب الكود من غير شاشة (${Quiet.why})")
        return true
    }

    /** The wallet's SIM; with one SIM, the phone's own; with two and none picked, null (never the other line). */
    @SuppressLint("MissingPermission")   // checked in start()
    private fun quietSub(ctx: Context, j: Job): Int? {
        if (j.sub >= 0) return j.sub
        val n = try { ctx.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoCount } catch (_: Exception) { 2 }
        if (n > 1) return null
        val d = SubscriptionManager.getDefaultVoiceSubscriptionId().takeIf { it >= 0 } ?: SubscriptionManager.getDefaultSubscriptionId()
        return d.takeIf { it >= 0 }
    }

    /** Sends one string and waits for Vodafone's answer ([qPage]), [QUIET_WAIT] at most ([qLate]). */
    private fun qSend(app: Context, j: Job, s: String, what: String): Boolean {
        val gen = ++j.qGen
        j.qLast = s
        j.log(what)
        val sent = Quiet.send(j.qSub, s) { asks, text -> if (job === j && !j.done && j.quiet && gen == j.qGen) qPage(app, j, asks, text) }
        if (sent) main.postDelayed({ if (job === j && !j.done && j.quiet && gen == j.qGen) qLate(app, j) }, QUIET_WAIT)
        return sent
    }

    private fun qLate(app: Context, j: Job) {
        if (!j.pinSent) qOff(app, j, "فودافون مردتش من غير شاشة")
        else end(app, j, "unsure", "فودافون مردتش بعد الرقم السري. استنى رسالة فودافون، هي اللي هتقول اتحوّل ولا لأ")
    }

    /**
     * Nothing that moves money was sent (no PIN): the talk with no screen stops and the screen way goes on (it waits
     * for the phone to be opened). Vodafone's open talk ends by itself in a minute.
     */
    private fun qOff(app: Context, j: Job, why: String) {
        if (j.pinSent) { end(app, j, "unsure", "$why بعد الرقم السري. استنى رسالة فودافون، هي اللي هتقول اتحوّل ولا لأ"); return }
        j.quiet = false; j.qGen++; j.flow = null
        j.confirmSent = false; j.pages.setLength(0); j.more = 0; j.seen = false; j.last = ""; j.lastNote = ""
        j.qWhy = why
        j.log("$why، فهيكمّل بشاشة فودافون")
        screenWay(app, j)
    }

    /** One of Vodafone's answers with no screen: [QuietFlow] says what to do next. */
    private fun qPage(app: Context, j: Job, asks: Boolean, raw: String?) {
        val store = Store(app)
        val flow = j.flow ?: return
        val text = (raw ?: "").trim()
        j.qGen++   // this answer came: its timeout is off
        if (text.isNotEmpty()) { j.seen = true; j.log("فودافون: $text") }
        // "حدثت مشكلة في الاتصال أو رمز MMI غير صالح" to a code (not an answer in the talk): the phone or the network
        // dropped it before Vodafone saw it (the screen way gets it now and then too), so it goes again, twice at most
        if (!j.pinSent && j.qLast.startsWith("*") && Ussd.glitch(text) && j.qRetries < 2) {
            j.qRetries++
            val code = j.qLast
            main.postDelayed({
                if (job === j && !j.done && j.quiet && !qSend(app, j, code, "مشكلة في الشبكة، طلب $code تاني من غير شاشة (${j.qRetries})"))
                    qOff(app, j, "مقدرش يطلب الكود تاني من غير شاشة (${Quiet.why})")
            }, 3000L + 2000L * j.qRetries)
            return
        }
        val act = flow.next(text, asks)
        if (flow.hashOk && store.getStr("xqh") != "ok") store.putStr("xqh", "ok")
        when (act) {
            is QuietFlow.Act.Send -> if (!qSend(app, j, act.s, act.what)) qOff(app, j, "مقدرش يرد من غير شاشة (${Quiet.why})")
            is QuietFlow.Act.Pin -> {
                val pin = j.takePin() ?: run { end(app, j, "stop", "الرقم السري اتمسح قبل ما يتكتب"); return }
                val reply = flow.pinReply(pin) ?: run { end(app, j, "stop", "الرقم السري مش أرقام"); return }
                j.pinSent = true; flow.pinDone()
                if (!qSend(app, j, reply, "بعت الرقم السري بـ «#» من غير شاشة")) end(app, j, "fail", "مقدرش يبعت الرقم السري لفودافون، فمفيش حاجة اتحوّلت")
            }
            is QuietFlow.Act.End -> {
                if (flow.pinRejected) quietBad(store, "فودافون قالت كده بعد الرقم السري من غير شاشة: ${act.text}")
                end(app, j, act.st, act.text + if (flow.pinRejected) "\n(لو الرقم السري كان صح، يبقى فودافون مبتقبلش الرقم السري بـ «#»، واتقفل. تقدر تجرّبه تاني من الإعدادات)" else "")
            }
            is QuietFlow.Act.Off -> {
                if (flow.hashBad) quietBad(store, act.why)
                qOff(app, j, act.why)
            }
        }
    }

    /** Locked with a password, fingerprint or pattern: Vodafone's screen won't show until it's opened. */
    fun secureLocked(ctx: Context): Boolean = try {
        ctx.getSystemService(KeyguardManager::class.java).let { it != null && it.isKeyguardLocked && it.isDeviceSecure }
    } catch (_: Exception) { false }

    /** Checks every second and a half if the phone was opened: then dials; after [LOCK_WAIT] it ends with nothing sent. */
    private fun waitOpen(app: Context, j: Job, since: Long) {
        if (job !== j || j.done || j.dialed) return
        if (!secureLocked(app)) { opened(app, j); return }
        if (System.currentTimeMillis() - since > LOCK_WAIT) {
            end(app, j, "fail", "الأندرويد فضل مقفول ومحدش فتحه، فالكود مااتطلبش ومفيش حاجة اتبعتت لفودافون. افتح الأندرويد وجرّب تاني")
            return
        }
        main.postDelayed({ waitOpen(app, j, since) }, 1500)
    }

    /**
     * Types the saved lock PIN on the lock screen (once); if the phone is still locked after it, the PIN is wiped.
     * The Infinix log of 2 Dec showed no lock screen at all when it looked ("XOSLauncher wallet": the request for it
     * went while the screen was still turning on). So it gets the lock screen up the way a person would, a step more
     * each time nothing is found (nothing is typed until the keys are found): (0) asks Android for it again, now that
     * the screen is on; (1) closes our screen, so the lock screen itself shows, and swipes up on it; (2) swipes again.
     */
    private fun autoUnlock(app: Context, j: Job) {
        if (job !== j || j.done || !j.waitOpen || j.unlockTried) return
        j.unlockTried = true
        when (j.unlockLooks) {
            0 -> { j.log("طلب شاشة أرقام القفل"); XferActivity.askUnlock(); main.postDelayed({ unlockSearch(app, j) }, 1200) }
            1 -> {
                j.log("قفل شاشته علشان شاشة القفل تبان، وسحب لفوق")
                XferActivity.close()
                main.postDelayed({ Unlock.swipeUp(app); main.postDelayed({ unlockSearch(app, j) }, 1300) }, 900)
            }
            else -> { j.log("سحب لفوق تاني"); Unlock.swipeUp(app); main.postDelayed({ unlockSearch(app, j) }, 1300) }
        }
    }

    private fun unlockSearch(app: Context, j: Job) {
        if (job !== j || j.done || !j.waitOpen) return
        Unlock.type(app) { r ->
            if (job !== j || j.done) return@type
            // a lock that didn't open by itself ends the transfer now (nothing went to Vodafone): no minutes of waiting
            when (r) {
                "typed" -> {
                    j.relock = true
                    j.log("كتب رقم قفل الشاشة (${Unlock.lastHow})")
                    live(app, j, "كتب رقم قفل شاشة الأندرويد لوحده، ومستني يتفتح. لسه مفيش حاجة اتبعتت لفودافون")
                    main.postDelayed({
                        if (job === j && !j.done && j.waitOpen && secureLocked(app)) {
                            j.relock = false
                            Unlock.failed(app)
                            j.log("الأندرويد فضل مقفول بعد ما كتبه")
                            end(app, j, "fail", "كتب رقم قفل الشاشة المحفوظ والأندرويد فضل مقفول، فاتمسح ومش هيتكتب تاني لحد ما تحفظه من جديد (الإعدادات ← التحويل ← «افتح قفل الشاشة لوحده»). مفيش حاجة اتبعتت لفودافون")
                        }
                    }, UNLOCK_WAIT)
                }
                "nokeys" -> {
                    j.log("ملقاش أزرار شاشة القفل فمكتبش حاجة (${Unlock.lastLook})")
                    // nothing was typed, so another look is safe: the next way of getting the lock screen up
                    if (j.unlockLooks < 2) {
                        j.unlockLooks++; j.unlockTried = false
                        live(app, j, "ملقاش أزرار شاشة القفل، بيحاول بطريقة تانية. لسه مفيش حاجة اتبعتت لفودافون")
                        main.postDelayed({ autoUnlock(app, j) }, 300)
                    } else end(app, j, "fail", "«محافظي» ملقاش أزرار شاشة القفل علشان يفتحه لوحده، فمفيش حاجة اتبعتت لفودافون. ${Unlock.lastLook}")
                }
                else -> end(app, j, "fail", "«التحويل التلقائي» مش شغال أو رقم قفل الشاشة مش محفوظ، فمقدرش يفتح القفل لوحده. مفيش حاجة اتبعتت لفودافون")
            }
        }
    }

    /**
     * «إلغاء» on the transfer's own screen. Before the PIN went nothing can have moved: Vodafone's box is closed and it
     * ends there. After it nobody can take it back, so only our screen goes, and the answer comes as a notification.
     */
    fun cancel(ctx: Context) {
        val j = job
        if (j == null || j.done || j.pinSent) { XferActivity.close(); return }
        UssdService.current()?.let { tap(it, false) }
        end(ctx, j, "stop", "اتلغى بإيدك قبل الرقم السري، فمفيش حاجة اتحوّلت")
    }

    /** Reads the screen every couple of seconds while it runs (the same screen twice is skipped in [onScreen]). */
    private fun keepLooking(j: Job) {
        if (job !== j || j.done || j.quiet) return
        UssdService.current()?.let { try { onScreen(it) } catch (_: Exception) { } }
        main.postDelayed({ keepLooking(j) }, LOOK_EVERY)
    }

    /** The steps so far go to the list (and the iPhone) now, not only when the transfer is over. */
    private fun live(app: Context, j: Job, msg: String) {
        val steps = JSONArray(synchronized(j.trace) { j.trace.toList() })
        Thread { record(Store(app), j.id, JSONObject().put("msg", msg).put("trace", steps)); refresh(app) }.start()
    }

    /** The phone was opened (from [waitOpen], or right away from our screen's unlock prompt): dial now. */
    fun opened(ctx: Context, j: Job) {
        if (job !== j || j.done || j.dialed || !j.waitOpen) return
        j.waitOpen = false
        j.log("الموبايل اتفتح، بيطلب الكود بالشاشة")
        XferActivity.update()
        main.postDelayed({ if (job === j && !j.dialed) dial(ctx.applicationContext, j) }, 700)
    }

    /** "مقفول بباسورد" / "مقفول من غير باسورد" / "مفتوح": for the step-by-step list. */
    private fun lockState(ctx: Context): String = try {
        val kg = ctx.getSystemService(KeyguardManager::class.java)
        "الموبايل " + when { kg == null || !kg.isKeyguardLocked -> "مفتوح"; kg.isDeviceSecure -> "مقفول بباسورد أو بصمة"; else -> "مقفول من غير باسورد" }
    } catch (_: Exception) { "" }

    /**
     * No answer in time. When Vodafone's screen never showed and the phone is locked with a password, it waits a
     * few minutes more (the screen may be held behind the lock, and shows when the phone is opened); else it ends.
     */
    private fun timeout(app: Context, j: Job, first: Boolean) {
        if (job !== j || j.done) return
        val locked = try { app.getSystemService(KeyguardManager::class.java).let { it.isKeyguardLocked && it.isDeviceSecure } } catch (_: Exception) { false }
        if (first && !j.seen && locked) {
            j.log("شاشة فودافون مظهرتش والموبايل مقفول بباسورد: مستني يتفتح")
            Thread { record(Store(app), j.id, JSONObject().put("msg", "مستني قفل شاشة الأندرويد يتفتح")); refresh(app) }.start()
            main.postDelayed({ timeout(app, j, first = false) }, 4 * 60_000L)
            return
        }
        UssdService.current()?.let { tap(it, false) }   // a Vodafone screen still open: close it, nothing gets typed after this
        // the PIN went and no answer came: it may well have gone through, so never "it didn't" (sent again = paid twice)
        if (j.pinSent) { end(app, j, "unsure", "فودافون مردتش بعد الرقم السري. استنى رسالة فودافون، هي اللي هتقول اتحوّل ولا لأ، ومتحوّلش تاني قبلها"); return }
        end(app, j, "fail", when {
            j.seen -> "فودافون مردتش في الوقت"
            locked -> "شاشة فودافون مبتظهرش والموبايل مقفول بباسورد. شيل قفل الشاشة من الأندرويد أو افتحه وجرّب تاني"
            else -> "مفيش أي رد من فودافون، ومفيش حاجة اتحوّلت. اتأكد إن الخط فيه شبكة وجرّب تاني"
        })
    }

    private fun finishEarly(app: Context, store: Store, id: String, base: JSONObject, why: String) {
        record(store, id, JSONObject(base.toString()).put("st", "fail").put("msg", why))
        if (base.optString("from") == "iphone") tellIphone(app, store, "✗ التحويل ماتمش", why, id)
        refresh(app)
    }

    /** Dials the code on the wallet's SIM. */
    @SuppressLint("MissingPermission")   // checked in start(), and a refusal is caught
    fun dial(ctx: Context, j: Job) {
        if (j.dialed || j.done) return
        j.dialed = true
        if (!j.timed) {
            j.timed = true
            val app = ctx.applicationContext
            main.postDelayed({ timeout(app, j, first = true) }, TIMEOUT)
            main.postDelayed({ keepLooking(j) }, LOOK_EVERY)
        }
        try {
            val tm = ctx.getSystemService(TelecomManager::class.java)
            val extras = Bundle()
            val h = handleFor(ctx, j.sub)
            if (h != null) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, h)
            else if (j.sub >= 0 && (try { tm.callCapablePhoneAccounts.size } catch (_: Exception) { 2 }) > 1) {
                // two SIMs and this one couldn't be picked: never let the phone dial it on the other line
                end(ctx.applicationContext, j, "fail", "مقدرتش أختار خط المحفظة دي للاتصال، فمش هحوّل من خط تاني"); return
            }
            tm.placeCall(Uri.fromParts("tel", j.code, null), extras)
            j.log("طلب الكود" + if (h != null) " على خط المحفظة" else "")
        } catch (e: Exception) {
            end(ctx.applicationContext, j, "fail", if (e is SecurityException) "«محافظي» محتاج إذن المكالمات" else "مقدرتش أطلب الكود (${e.javaClass.simpleName})")
        }
    }

    /** The SIM of the wallet: "s<id>" lines carry the SIM's id, "1"/"2" its slot. -1 = the phone's default. */
    @SuppressLint("MissingPermission")   // only called with the permission (phonePerm)
    private fun subFor(ctx: Context, store: Store, account: String): Int {
        val line = account.removePrefix(Wallet.VODAFONE.key)
        val sub = when {
            line.startsWith("s") -> line.substring(1).toIntOrNull() ?: -1
            line.toIntOrNull() != null && phonePerm(ctx) -> try {
                ctx.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfoForSimSlotIndex(line.toInt() - 1)?.subscriptionId ?: -1
            } catch (_: Exception) { -1 }
            else -> -1
        }
        return if (SmsApp.valid(sub)) sub else -1
    }

    @SuppressLint("MissingPermission")   // only called with the permission (phonePerm)
    private fun handleFor(ctx: Context, sub: Int): PhoneAccountHandle? {
        if (sub < 0 || !phonePerm(ctx)) return null
        return try {
            val tm = ctx.getSystemService(TelecomManager::class.java)
            val tel = ctx.getSystemService(TelephonyManager::class.java)
            val all = tm.callCapablePhoneAccounts
            all.firstOrNull { h ->
                val s = if (Build.VERSION.SDK_INT >= 30) try { tel.getSubscriptionId(h) } catch (_: Exception) { -1 } else h.id?.toIntOrNull() ?: -1
                s == sub
            } ?: run {
                val iccid = try { ctx.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfo(sub)?.iccId } catch (_: Exception) { null }
                if (!iccid.isNullOrBlank()) all.firstOrNull { it.id == iccid || it.id.startsWith(iccid) } else null
            }
        } catch (_: Exception) { null }
    }

    // ---------- each USSD screen ----------

    private val PHONE_PKGS = setOf("com.android.phone", "com.android.server.telecom", "com.android.stk",
        "com.samsung.android.app.telephonyui", "com.google.android.dialer", "com.android.dialer")

    private fun phoneish(ctx: Context, pkg: String?): Boolean {
        if (pkg.isNullOrBlank() || pkg == ctx.packageName) return false
        if (pkg in PHONE_PKGS) return true
        val p = pkg.lowercase()
        return p.contains("phone") || p.contains("telecom") || p.contains("telephony") || p.contains("dialer") || p.contains("ussd") || p.contains("stk")
    }

    /** The Vodafone screen on display, if there is one: the active window first, then any window from the phone app. */
    private fun ussdRoot(svc: AccessibilityService): AccessibilityNodeInfo? {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { svc.rootInActiveWindow?.let { roots += it } } catch (_: Exception) { }
        try { for (w in svc.windows) w.root?.let { roots += it } } catch (_: Exception) { }
        return roots.firstOrNull { phoneish(svc, it.packageName?.toString()) }
    }

    private class Seen(val text: String, val input: AccessibilityNodeInfo?)

    /** The words on the screen (not what's typed in the box, not the buttons), and the box to type in. */
    private fun read(root: AccessibilityNodeInfo): Seen {
        val sb = StringBuilder()
        var input: AccessibilityNodeInfo? = null
        var count = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 25 || count++ > 400) return
            val cls = n.className?.toString() ?: ""
            if (n.isEditable || cls.contains("EditText")) { if (input == null) input = n; return }
            if (!cls.contains("Button")) n.text?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append('\n') }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Exception) { null }, depth + 1)
        }
        walk(root, 0)
        return Seen(sb.toString().trim(), input)
    }

    private val SEND = Regex("^(send|إرسال|ارسال|reply|رد|ok|موافق|حسنا|حسنًا|حسناً|yes|نعم|تم|إرسال الرد)$", RegexOption.IGNORE_CASE)
    private val CANCEL = Regex("^(cancel|إلغاء|الغاء|dismiss|close|إغلاق|اغلاق|خروج|exit)$", RegexOption.IGNORE_CASE)

    private fun button(root: AccessibilityNodeInfo, id: String, words: Regex): AccessibilityNodeInfo? {
        try { root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isEnabled }?.let { return it } } catch (_: Exception) { }
        var found: AccessibilityNodeInfo? = null
        var count = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || found != null || depth > 25 || count++ > 400) return
            val t = n.text?.toString()?.trim() ?: ""
            if (t.isNotEmpty() && words.matches(t) && n.isEnabled) { found = if (n.isClickable) n else n.parent ?: n; return }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Exception) { null }, depth + 1)
        }
        walk(root, 0)
        return found
    }

    private fun tap(svc: AccessibilityService, positive: Boolean) {
        val root = ussdRoot(svc) ?: return
        val b = if (positive) button(root, "android:id/button1", SEND) else button(root, "android:id/button2", CANCEL)
        val done = try { b?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true } catch (_: Exception) { false }
        if (done) return
        // no button found: "send" from the keyboard, or back to close the screen
        if (positive && Build.VERSION.SDK_INT >= 30) {
            val input = read(root).input
            if (input != null && try { input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) } catch (_: Exception) { false }) return
        }
        if (!positive) try { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) } catch (_: Exception) { }
    }

    private fun type(input: AccessibilityNodeInfo, text: String): Boolean = try {
        input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
    } catch (_: Exception) { false }

    /** Called by [UssdService] for every screen change while a transfer runs. */
    fun onScreen(svc: AccessibilityService) {
        val j = job ?: return
        if (j.done) return
        val root = ussdRoot(svc) ?: return
        val s = read(root)
        if (s.text.isBlank()) return
        // the same screen again (it redraws while we type) is skipped; a new window with the same words is not
        val key = root.windowId.toString() + (if (s.input != null) "?" else "!") + s.text
        if (key == j.last) return
        j.last = key
        j.seen = true
        j.log("شاشة: " + s.text)
        val step = Ussd.step(s.text, s.input != null, j.to, j.pinSent, j.confirmSent, j.pages.toString())
        // a question already answered (from its notification, or this same screen): nothing more to do here
        if (s.input != null && step in ANSWERS && !j.claim(s.text)) return
        when (step) {
            Ussd.Step.WAIT -> { }
            Ussd.Step.MORE -> {
                val key = Ussd.moreKey(s.text)
                if (key == null || j.more >= 4 || !type(s.input!!, key)) { tap(svc, false); end(svc, j, "stop", j.pages.toString() + s.text); return }
                j.more++; j.pages.append(s.text).append('\n')
                j.log("طلب باقي الرسالة ($key)")
                main.postDelayed({ tap(svc, true) }, 350)
            }
            Ussd.Step.PIN -> {
                j.log("كتب الرقم السري في الشاشة")
                val pin = j.takePin()
                if (pin == null || !type(s.input!!, pin)) { tap(svc, false); end(svc, j, "stop", "مقدرتش أكتب الرقم السري في شاشة فودافون"); return }
                j.pinSent = true
                main.postDelayed({ tap(svc, true) }, 350)
            }
            Ussd.Step.CONFIRM -> {
                j.log("أكد بـ 1 في الشاشة")
                if (!type(s.input!!, "1")) { tap(svc, false); end(svc, j, "stop", "مقدرتش أأكد في شاشة فودافون"); return }
                j.confirmSent = true
                main.postDelayed({ tap(svc, true) }, 350)
            }
            Ussd.Step.STOP -> { tap(svc, false); end(svc, j, "stop", j.pages.toString() + s.text) }
            // done: an answer screen is closed with OK; a "done" with a box under it is closed without sending anything
            Ussd.Step.OK -> { tap(svc, s.input == null); end(svc, j, "ok", s.text) }
            Ussd.Step.FAIL -> { tap(svc, true); if (retryable(j, s.text)) retry(svc, j) else end(svc, j, "fail", s.text) }
            Ussd.Step.UNSURE -> { tap(svc, true); end(svc, j, "unsure", s.text) }
        }
    }

    /** A network hiccup before anything was typed: Vodafone never saw the code, so once more is safe. */
    private fun retryable(j: Job, text: String) = !j.pinSent && !j.confirmSent && j.retries < 1 && Ussd.glitch(text)

    private fun retry(ctx: Context, j: Job) {
        j.retries++
        j.log("مشكلة في الشبكة، بيطلب الكود تاني")
        j.dialed = false; j.last = ""; j.lastNote = ""; j.pages.setLength(0); j.more = 0
        val app = ctx.applicationContext
        main.postDelayed({ if (job === j && !j.done) dial(app, j) }, 4000)
    }

    // ---------- Vodafone's answer as a notification ----------

    private val ANSWERS = setOf(Ussd.Step.PIN, Ussd.Step.CONFIRM, Ussd.Step.MORE)

    private val VF_WORDS = Regex("فودافون|كاش|محفظ|جنيه|رصيد|تحويل|vodafone|cash|wallet|ussd|mmi|\\b1\\s*[-.)]", RegexOption.IGNORE_CASE)

    /** All the words of a notification. */
    private fun noteText(n: Notification): String {
        val e = n.extras ?: return ""
        val parts = LinkedHashSet<String>()
        for (k in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUMMARY_TEXT))
            e.getCharSequence(k)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() }?.let { s -> parts += s } }
        // a longer text holds the shorter one: keep the longest of each
        return parts.filter { p -> parts.none { it != p && it.contains(p) } }.joinToString("\n")
    }

    private fun send(ctx: Context, pi: PendingIntent?, fill: Intent?): Boolean {
        if (pi == null) return false
        return try {
            val opts = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle() else null
            pi.send(ctx, 0, fill, null, null, null, opts); true
        } catch (_: Exception) { false }
    }

    /** Types [value] into the notification's own reply box (the one that shows under "رد"), and sends it. */
    private fun reply(ctx: Context, a: Notification.Action, value: String): Boolean {
        val inputs = a.remoteInputs ?: return false
        val results = Bundle().apply { for (r in inputs) putCharSequence(r.resultKey, value) }
        val fill = Intent()
        RemoteInput.addResultsToIntent(inputs, fill, results)
        if (Build.VERSION.SDK_INT >= 28) RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT)
        return send(ctx, a.actionIntent, fill)
    }

    /**
     * Some phones show Vodafone's question as a notification instead of a box on the screen (it pops up at
     * the top and goes into the notification list). Read the same way as a screen: the PIN or the
     * confirmation goes into the notification's reply box; with no reply box, the notification is opened so
     * the box shows and [onScreen] answers it; a final answer ends the transfer. Called from [NoteListener]
     * and [UssdService], whichever hears it first.
     */
    fun onNote(ctx: Context, pkg: String?, n: Notification?) {
        val j = job ?: return
        if (j.done || n == null || !phoneish(ctx, pkg)) return
        if (n.category == Notification.CATEGORY_CALL || n.category == "missed_call") return   // a call, not Vodafone's answer
        val text = noteText(n)
        if (text.isBlank()) return
        val key = text.replace(Regex("\\s+"), " ").trim()
        if (key == j.lastNote) return
        j.lastNote = key
        j.seen = true
        val replyAction = n.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() }
        j.log("إشعار" + (if (replyAction != null) " فيه رد" else "") + ": " + text)
        if (Ussd.asks(text) || Ussd.moreKey(text) != null) {
            if (!j.claim(text)) return
            if (replyAction == null) {
                // no reply box in it: open it, so Vodafone's box shows on the screen
                j.log("فتح الإشعار")
                if (!send(ctx, n.contentIntent, null)) j.log("مقدرش يفتح الإشعار")
                return
            }
            when (Ussd.step(text, true, j.to, j.pinSent, j.confirmSent, j.pages.toString())) {
                Ussd.Step.OK -> end(ctx, j, "ok", text)   // Vodafone's "done", with "0:مزيد" for its ads
                Ussd.Step.MORE -> {
                    val key = Ussd.moreKey(text)
                    if (key == null || j.more >= 4 || !reply(ctx, replyAction, key)) { end(ctx, j, "stop", j.pages.toString() + text); return }
                    j.more++; j.pages.append(text).append('\n'); j.log("طلب باقي الرسالة من الإشعار ($key)")
                }
                Ussd.Step.PIN -> {
                    val pin = j.takePin()
                    if (pin == null || !reply(ctx, replyAction, pin)) { end(ctx, j, "stop", "مقدرتش أكتب الرقم السري في إشعار فودافون"); return }
                    j.pinSent = true; j.log("رد على الإشعار بالرقم السري")
                }
                Ussd.Step.CONFIRM -> {
                    if (!reply(ctx, replyAction, "1")) { end(ctx, j, "stop", "مقدرتش أأكد في إشعار فودافون"); return }
                    j.confirmSent = true; j.log("رد على الإشعار بـ 1")
                }
                else -> end(ctx, j, "stop", j.pages.toString() + text)   // a second PIN question, or a confirmation for another number
            }
            return
        }
        when (Ussd.step(text, false, j.to, j.pinSent, j.confirmSent)) {
            Ussd.Step.OK -> end(ctx, j, "ok", text)
            Ussd.Step.FAIL -> if (retryable(j, text)) retry(ctx, j) else end(ctx, j, "fail", text)
            Ussd.Step.WAIT -> { }   // "running…"
            // a menu, or words it doesn't know but clearly Vodafone's: open it so it shows on the screen, and keep waiting
            else -> if (VF_WORDS.containsMatchIn(text)) { j.log("فتح الإشعار"); send(ctx, n.contentIntent, null) }
        }
    }

    /** The transfer is over: the list, this phone's notification, the iPhone. */
    private fun end(ctx: Context, j: Job, st: String, text: String) {
        synchronized(this) { if (j.done) return; j.done = true }
        j.wipe()
        UssdService.watch(false)
        XferActivity.close()
        val app = ctx.applicationContext
        // the app opened the lock for it: locked again, the way the owner left it (after Vodafone's last screen closes)
        if (j.relock) { j.log("قفل شاشة الأندرويد تاني"); main.postDelayed({ relock(app) }, 1500) }
        val msg = (if (st == "fail") Ussd.plain(text) else text).replace(Regex("\\s+"), " ").trim().take(400)
        val amt = Notifier.fmt(j.amount.toDouble())
        val title = when (st) {
            "ok" -> "✓ اتحوّل $amt ج لـ ${j.to}"
            "unsure" -> "تحويل $amt ج لـ ${j.to}: شوف ردّ فودافون"
            "stop" -> "✋ وقفت تحويل $amt ج لـ ${j.to}"
            else -> "✗ تحويل $amt ج لـ ${j.to} ماتمش"
        }
        Thread {
            val store = Store(app)
            // Vodafone's SMS already came for it: it went through, whatever the last screen said
            val proven = proven(store, j.id)
            record(store, j.id, JSONObject().put("st", if (proven) "ok" else st).put("msg", msg)
                .put("trace", JSONArray(synchronized(j.trace) { j.trace.toList() })))
            note(app, if (proven) "✓ اتحوّل $amt ج لـ ${j.to}" else title, msg, false)
            // one notification on the iPhone per transfer: Vodafone's SMS (matchSms) when it comes. A transfer that went
            // through (or may have) waits [SMS_WAIT] for it; only if it doesn't come does Vodafone's last screen go
            if (j.from == "iphone" && !proven) {
                if (st == "ok" || st == "unsure") {
                    val wl = SmsSource.awake(app, "xfsms", SMS_WAIT + 15_000L)
                    main.postDelayed({
                        Thread {
                            try { val s = Store(app); if (!proven(s, j.id)) tellIphone(app, s, title, msg, j.id) }
                            finally { try { if (wl.isHeld) wl.release() } catch (_: Exception) { } }
                        }.start()
                    }, SMS_WAIT)
                } else tellIphone(app, store, title, msg, j.id)
            }
            refresh(app)
        }.start()
    }

    /** Locks the phone the app opened for a transfer (Android 9+; on older ones the screen's own timeout locks it). */
    private fun relock(app: Context) {
        if (Build.VERSION.SDK_INT < 28) return
        val open = try { app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false } catch (_: Exception) { false }
        if (!open) return
        try { UssdService.current()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) } catch (_: Exception) { }
    }

    private fun tellIphone(app: Context, store: Store, title: String, text: String, id: String) {
        if (!Sync.isOn(store)) return
        Thread { try { Sync.notify(app, store, listOf(Notifier.Msg(title, text, "x$id", page = true))) } catch (_: Exception) { } }.start()
    }

    private fun refresh(app: Context) {
        MainActivity.refreshIfOpen()
        Sync.soon(app)
    }

    /** The transfers' notification channel (made if it isn't there yet). */
    fun channel(ctx: Context): String {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(
            NotificationChannel(CH, "التحويلات من التطبيق", NotificationManager.IMPORTANCE_HIGH).apply { description = "تحويل فودافون كاش من «محافظي» أو من الآيفون" })
        return CH
    }

    private fun note(ctx: Context, title: String, text: String, ongoing: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        channel(ctx)
        val open = PendingIntent.getActivity(ctx, 7, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(NOTE, Notification.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_stat).setColor(0xFF1E5AA8.toInt())
            .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open).setOngoing(ongoing).setAutoCancel(!ongoing).setOnlyAlertOnce(ongoing)
            .build())
    }
}

/**
 * «التحويل التلقائي» in Android's accessibility settings. It looks at the screen only while a transfer
 * runs, and only at the phone app's USSD screens; the rest of the time it only listens for notifications
 * (a second signal, besides [NoteListener], that a new SMS landed).
 */
class UssdService : AccessibilityService() {
    companion object {
        @Volatile private var self: WeakReference<UssdService>? = null
        val on: Boolean get() = self?.get() != null
        fun current(): UssdService? = self?.get()

        /** Screens too while a transfer runs; only notifications the rest of the time. */
        fun watch(screens: Boolean) { self?.get()?.let { s -> Handler(Looper.getMainLooper()).post { s.events(screens) } } }
    }

    private fun events(screens: Boolean) {
        try {
            val i = serviceInfo ?: return
            i.eventTypes = AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED or
                (if (screens) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED else 0)
            i.flags = i.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            serviceInfo = i
        } catch (_: Exception) { }
    }

    override fun onServiceConnected() {
        self = WeakReference(this)
        val j = Xfer.job
        events(j != null && !j.done)
        WatchService.start(this)
        AccWatch.connected(this)   // the screens and the iPhone say "ready" now, not with the next change
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val n = e.parcelableData as? Notification
            // a transfer is running and the phone shows Vodafone's answer as a notification
            Xfer.job?.let { j -> if (!j.done) try { Xfer.onNote(this, e.packageName?.toString(), n) } catch (_: Exception) { } }
            if (!NoteListener.connected && NoteListener.maybeSms(this, e.packageName?.toString(), n)) { WatchService.saw("acc"); Poke.now(this, "acc") }
            return
        }
        val j = Xfer.job ?: return
        if (j.done) return
        if (e.packageName?.toString() == packageName) return   // our own transfer screen counting its seconds
        try { Xfer.onScreen(this) } catch (_: Exception) { }
    }

    override fun onInterrupt() { }

    override fun onUnbind(intent: Intent?): Boolean {
        if (self?.get() === this) self = null
        AccWatch.gone(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (self?.get() === this) self = null
        super.onDestroy()
    }
}

/**
 * A full, solid screen for the few seconds of a transfer: it wakes the phone and covers the lock screen, so
 * Vodafone's screen shows on top of it, then dials. It has to be solid: Android lets a screen hide the lock
 * only when it fills the display (the first version was see-through, the lock stayed on top of Vodafone's
 * screen, and the transfer waited until the phone was opened). It closes itself when the transfer is over.
 *
 * It says what's happening, counts the seconds and has a way out. It used to be a dark page with no button that
 * could stay for more than a minute on a weak network: it looked like the app was stuck, and closing the app by
 * force makes Android switch «التحويل التلقائي» off (see [AccWatch]).
 */
class XferActivity : Activity() {
    companion object {
        @Volatile private var cur: WeakReference<XferActivity>? = null
        fun close() { cur?.get()?.let { a -> a.runOnUiThread { a.finish() } } }
        /** The phone was opened: the screen says it's transferring now. */
        fun update() { cur?.get()?.let { a -> a.runOnUiThread { a.show() } } }
        /** Asks Android for the lock screen again (the first time its keys weren't found). */
        fun askUnlock() { cur?.get()?.let { a -> a.runOnUiThread { a.unlock() } } }
    }

    private lateinit var title: TextView
    private lateinit var text: TextView
    private lateinit var count: TextView
    private lateinit var out: TextView
    private val clock = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { show(); clock.postDelayed(this, 1000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cur = WeakReference(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val j = Xfer.job
        setContentView(page())
        if (j == null || j.done) { finish(); return }
        tick.run()
        // the lock goes away by itself with no password; with one, Android asks for it (fingerprint or password)
        // right away, and Xfer dials the moment it's open (Vodafone's screen doesn't show over a locked phone)
        unlock()
        if (!j.waitOpen) Handler(Looper.getMainLooper()).postDelayed({ Xfer.job?.let { if (it === j) Xfer.dial(this, it) } }, 600)
        Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 12 * 60_000L)
    }

    private fun page(): View {
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        fun line(size: Float, color: Long, top: Int) = TextView(this).apply {
            textSize = size
            setTextColor(color.toInt())
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = px(top) }
        }
        title = line(24f, 0xFFFFFFFF, 0)
        text = line(17f, 0xFFD5D9DE, 14)
        count = line(14f, 0xFF9AA2AB, 14)
        out = line(17f, 0xFFFFFFFF, 30).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = px(30) }
            minWidth = px(210)
            minHeight = px(52)
            setPadding(px(24), px(12), px(24), px(12))
            background = GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(0xFF2B2F35.toInt()); setStroke(px(1), 0xFF59616B.toInt()) }
            setOnClickListener { Xfer.cancel(applicationContext) }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(0xFF16181B.toInt())
            setPadding(px(28), px(28), px(28), px(28))
            for (v in listOf(title, text, count, out)) addView(v)
            // a tap asks for the unlock again (if the fingerprint prompt was closed)
            setOnClickListener { unlock() }
        }
    }

    private var askedOnFocus = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // the first request (from onCreate) can go while the screen is still turning on, and get lost
        if (hasFocus && !askedOnFocus) { askedOnFocus = true; unlock() }
    }

    private fun unlock() {
        val kg = getSystemService(KeyguardManager::class.java) ?: return
        if (!kg.isKeyguardLocked || Build.VERSION.SDK_INT < 26) return
        try {
            kg.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { Xfer.job?.let { if (!it.done) Xfer.opened(this@XferActivity, it) } }
            })
        } catch (_: Exception) { }
    }

    private fun put(v: TextView, s: String) { if (v.text.toString() != s) v.text = s }

    /** What's happening now, in words (called every second, and when something changes). */
    fun show() {
        val j = Xfer.job ?: return
        val amt = Notifier.fmt(j.amount.toDouble())
        put(title, "بيحوّل $amt ج\nلـ ${j.to}")
        put(text, when {
            j.waitOpen && Unlock.has(this) -> "🔓 بيفتح قفل الشاشة لوحده علشان يحوّل.\nلسه مفيش حاجة اتبعتت لفودافون."
            j.waitOpen -> "🔒 افتح الموبايل (بصمة أو باسورد) والتحويل هيكمل لوحده.\nفودافون بتسأل عن الرقم السري في شاشتها، ومبتظهرش والموبايل مقفول.\nلسه مفيش حاجة اتبعتت لفودافون."
            j.pinSent -> "✓ الرقم السري اتكتب.\n⏳ مستني ردّ فودافون."
            j.seen -> "⏳ فودافون ردّت، وبيكمّل الخطوات."
            j.dialed -> "⏳ طلب الكود، ومستني فودافون ترد."
            else -> "⏳ بيطلب كود التحويل."
        })
        val s = ((System.currentTimeMillis() - j.startedAt) / 1000).coerceAtLeast(0)
        put(count, "بقاله $s ثانية · الشاشة دي بتقفل لوحدها" + if (s >= 20 && !j.waitOpen) "\nالشبكة بطيئة شوية. متقفلش التطبيق من «إغلاق الكل»." else "")
        put(out, if (j.pinSent) "اقفل الشاشة دي" else "إلغاء التحويل")
    }

    override fun onDestroy() {
        clock.removeCallbacks(tick)
        if (cur?.get() === this) cur = null
        super.onDestroy()
    }
}
