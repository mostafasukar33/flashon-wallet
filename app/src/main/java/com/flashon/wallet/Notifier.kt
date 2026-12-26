package com.flashon.wallet

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

object Notifier {
    private const val CH = "limits"

    fun fmt(n: Double): String {
        val r = Math.round(n * 100) / 100.0
        return if (r % 1.0 == 0.0) String.format(Locale.US, "%,d", r.toLong()) else String.format(Locale.US, "%,.2f", r)
    }

    private fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        Tone.channels(ctx)   // money ("tx" before): with the cashier sound
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "حدود المحافظ", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "تنبيهات حدود الاستلام والتحويل"
            })
        }
    }

    fun post(ctx: Context, id: Int, title: String, text: String, ch: String = CH) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        channel(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, ch)
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(0xFF1E5AA8.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (ch == Tone.CH_MONEY) Tone.post(ctx, nm, id, n, ch) else nm.notify(id, n)
    }

    /**
     * One notification (on this phone, or sent to the iPhone). For Bark on the iPhone also: its group, how loud it
     * is (timeSensitive goes through «التركيز», active is a plain one), a code to copy, a link to open (tel: for a call).
     * [cash] = money in or out (the cashier sound). [page] = the answer to something asked from the iPhone's page: it goes
     * as the page's own notification first (the page unlocks it itself), and through Bark only if that didn't go.
     */
    class Msg(val title: String, val text: String, val tag: String, val cash: Boolean = false,
              val group: String? = null, val level: String? = null, val copy: String? = null, val url: String? = null, val page: Boolean = false)

    /** Is this SMS money in or out (or a wallet message with an amount the app couldn't place), for the cashier sound. */
    fun isMoney(store: Store, raw: com.flashon.wallet.core.RawSms): Boolean = try {
        val p = com.flashon.wallet.core.Parser.parse(raw)
        if (p == null || p.amount == null) false else {
            val l = store.learned()
            val t = l.overrides[raw.id] ?: (if (p.type == com.flashon.wallet.core.TxType.UNKNOWN) l.rules[p.signature] else null) ?: p.type
            t == com.flashon.wallet.core.TxType.IN || t == com.flashon.wallet.core.TxType.OUT || t == com.flashon.wallet.core.TxType.UNKNOWN
        }
    } catch (_: Exception) { false }

    /**
     * The iPhone message for a new SMS, read from that SMS alone (no full ledger), so it can go out
     * the moment the SMS lands. Messages that need the full history to understand return nothing
     * here and go out right after, from [announce].
     */
    fun quick(store: Store, sms: List<com.flashon.wallet.core.RawSms>): List<Msg> {
        val l = store.learned()
        val out = ArrayList<Msg>()
        for (raw in sms) {
            val p = com.flashon.wallet.core.Parser.parse(raw) ?: continue
            l.overrides[raw.id]?.let { p.type = it } ?: run { if (p.type == com.flashon.wallet.core.TxType.UNKNOWN) l.rules[p.signature]?.let { p.type = it } }
            val a = p.amount ?: continue
            val label = l.accountNames[p.wallet.key + raw.sim]?.takeIf { it.isNotBlank() }
                ?: l.accountNames[p.wallet.key]?.takeIf { it.isNotBlank() } ?: p.wallet.label
            val name = p.phone?.let { l.names[it] } ?: p.smsName ?: p.phone
            // a "balance" equal to the amount is the price read twice (the ledger drops it too), so it isn't shown
            val bal = p.balance?.takeIf { Math.abs(it - a) > 0.011 }?.let { " · الرصيد ${fmt(it)}" } ?: ""
            out += when (p.type) {
                com.flashon.wallet.core.TxType.IN -> Msg("+${fmt(a)} ج" + (name?.let { " من $it" } ?: ""), label + bal, raw.id, true)
                com.flashon.wallet.core.TxType.OUT -> {
                    val kind = p.kind.ifBlank { "صادر" }
                    val fee = if (p.fee > 0) " + ${fmt(p.fee)} رسوم" else ""
                    Msg("−${fmt(a)} ج" + (name?.let { " لـ $it" } ?: ""), kind + fee + " · " + label + bal, raw.id, true)
                }
                else -> continue
            }
        }
        return out
    }

    /**
     * One notification for each new money message (ids = messages that just arrived).
     * Shown here if "notify with every transaction" is on; always returned, for the other phone.
     */
    fun announce(ctx: Context, store: Store, ids: Collection<String>): List<Msg> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<Msg>()
        val led = store.ledger()
        for (p in led.all) {
            if (p.sms.id !in ids) continue
            val acc = led.account(p)
            val label = led.accountLabel(acc)
            val a = p.amount ?: continue
            val m = when (p.type) {
                com.flashon.wallet.core.TxType.IN -> {
                    val who = led.displayName(p)?.let { " من $it" } ?: ""
                    Msg("+${fmt(a)} ج$who", label + (p.balance?.let { " · الرصيد ${fmt(it)}" } ?: ""), p.sms.id, true)
                }
                com.flashon.wallet.core.TxType.OUT -> {
                    val who = led.displayName(p)?.let { " لـ $it" } ?: ""
                    val fee = if (p.fee > 0) " + ${fmt(p.fee)} رسوم" else ""
                    Msg("−${fmt(a)} ج$who", p.kind + fee + " · " + label + (p.balance?.let { " · الرصيد ${fmt(it)}" } ?: ""), p.sms.id, true)
                }
                com.flashon.wallet.core.TxType.UNKNOWN ->
                    Msg("رسالة مش مفهومة · $label", "فيها ${fmt(a)} ج. افتح التطبيق وحدد هي وارد ولا صادر.", p.sms.id)
                else -> null
            } ?: continue
            out += m
            if (store.txNotify && !SmsApp.isDefault(ctx)) post(ctx, 1000 + (p.sms.id.hashCode() and 0x7ffffff), m.title, m.text, Tone.CH_MONEY)
        }
        return out
    }

    /** Looks at the limits after a new message and warns once per month/day for each situation. */
    fun check(ctx: Context, store: Store = Store(ctx)) {
        val led = store.ledger()
        val month = YearMonth.now().toString()
        val day = LocalDate.now().toString()
        for ((idx, acc) in led.accounts.withIndex()) {
            val lim = led.limitsFor(acc)
            val n = led.now(acc)
            if (!n.hasData) continue
            val label = led.accountLabel(acc)
            val base = 100 + idx * 10
            fun once(key: String): Boolean {
                val k = "n_${key}_${acc.key}"
                val stamp = if (key.startsWith("day")) day else month
                if (store.getStr(k) == stamp) return false
                store.putStr(k, stamp); return true
            }
            // receive limit
            if (n.monthReceived >= lim.monthReceive && lim.monthReceive > 0) {
                if (once("rcv100")) post(ctx, base + 1, "$label: قفلت حد الاستلام", "استلمت ${fmt(n.monthReceived)} الشهر ده. مش هتقدر تستلم تاني لحد أول الشهر الجاي.")
            } else if (n.monthReceived >= lim.monthReceive * 0.75 && lim.monthReceive > 0) {
                if (once("rcv75")) post(ctx, base + 2, "$label: قربت من حد الاستلام", "فاضلك ${fmt(n.receiveLeft)} بس تستلمهم الشهر ده.")
            }
            // money that will be locked until next month
            val lk = "n_lock_${acc.key}_$month"
            val last = store.getDouble(lk)
            if (n.lockedNextMonth > 0.5 && n.lockedNextMonth > last + 0.5) {
                store.putDouble(lk, n.lockedNextMonth)
                post(ctx, base + 3, "$label: ${fmt(n.lockedNextMonth)} ج هيتقفل عليهم",
                    "في المحفظة ${fmt(n.balance ?: 0.0)}، وفاضلك تحوّل ${fmt(n.sendLeftMonth)} بس الشهر ده. الباقي يتحوّل من أول الشهر الجاي.")
            }
            // daily send limit
            if (lim.daySend > 0) {
                if (n.daySent >= lim.daySend) {
                    if (once("day100")) post(ctx, base + 4, "$label: قفلت حد التحويل النهارده", "حوّلت ${fmt(n.daySent)} النهارده. الحد يتجدد الساعة 12 بالليل.")
                } else if (lim.daySend > 10000 && n.daySent >= lim.daySend - 10000) {
                    if (once("day90")) post(ctx, base + 5, "$label: قربت من حد اليوم", "فاضلك ${fmt(n.sendLeftDay)} بس تحوّلهم النهارده.")
                }
            }
            // daily receive limit (only if turned on)
            if (lim.dayReceiveOn && lim.dayReceive > 0 && n.dayReceived >= lim.dayReceive) {
                if (once("dayr100")) post(ctx, base + 6, "$label: قفلت حد الاستلام النهارده", "استلمت ${fmt(n.dayReceived)} النهارده.")
            }
        }
    }

    // ---------- start of month reminder ----------
    fun scheduleMonthStart(ctx: Context) {
        val zone = ZoneId.systemDefault()
        val next = YearMonth.now().plusMonths(1).atDay(1).atTime(LocalTime.of(9, 30)).atZone(zone).toInstant().toEpochMilli()
        val pi = PendingIntent.getBroadcast(
            ctx, 7, Intent(ctx, MonthReceiver::class.java).setAction(MonthReceiver.ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        ctx.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC_WAKEUP, next, pi)
    }

    fun monthStarted(ctx: Context) {
        val store = Store(ctx)
        val key = "n_monthstart"
        val m = YearMonth.now().toString()
        if (store.getStr(key) == m) return
        store.putStr(key, m)
        val led = store.ledger()
        val prev = YearMonth.now().minusMonths(1)
        val parts = ArrayList<String>()
        for (acc in led.accounts) {
            val locked = led.lockedAtEndOf(prev, acc)
            if (locked > 0.5) parts += "${fmt(locked)} في ${led.accountLabel(acc)}"
        }
        val text = if (parts.isEmpty()) "حدود الاستلام والتحويل رجعت من الأول لكل المحافظ."
        else "الفلوس اللي كانت متقفلة بقت متاحة: ${parts.joinToString(" و")}."
        if (led.all.isNotEmpty()) post(ctx, 300, "اتفتح حد الشهر الجديد", text)
    }
}

class MonthReceiver : BroadcastReceiver() {
    companion object { const val ACTION = "com.flashon.wallet.MONTH_START" }

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                if (intent.action == ACTION) Notifier.monthStarted(context)
                Notifier.scheduleMonthStart(context)
                if (intent.action != ACTION) { WatchService.start(context); SmsSource.catchUp(context, "boot") }   // after a restart or an update
            } catch (_: Exception) {
            } finally { pending.finish() }
        }.start()
    }
}
