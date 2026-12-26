// w.flashoneg.com: the Android app uploads its screen data, already locked on the phone with a key
// made from the user's password. A browser with the link + password opens it read-only, and gets
// a notification (Web Push) the moment a wallet SMS lands on the Android.
// The server never sees the password, the key or any number: it holds scrambled bytes, a hash of the
// phone's upload token, and a hash of the "proof" (made from the key) a viewer must show to download.
// Transfers from the iPhone: the iPhone locks the request (number, amount, PIN) with the same key; the
// server keeps the scrambled bytes 10 minutes at most and says "cmd" to the Android on its WebSocket.
import { DurableObject } from 'cloudflare:workers';
import VIEW from './view.html';
import SW from './sw.txt';
import ICON from './icon.bin';

const MAX = 6 * 1024 * 1024;      // one upload, encrypted and gzipped
const CHUNK = 900 * 1024;         // under the 1 MB SQLite row limit
const ID = /^[A-Za-z0-9_-]{16}$/;
const TRIES = 10, LOCK_MS = 60 * 60 * 1000;   // wrong passwords: 10, then wait an hour
const MAX_SUBS = 10;
const CMD_TTL = 10 * 60 * 1000, CMD_MAX = 20, CMD_SIZE = 2000;   // a transfer request: kept 10 minutes at most
const LIVE_MS = 11 * 60 * 1000;   // the Android pings every 4 minutes (longer while the phone sleeps)
// «حالة الأندرويد»: the phone sends its state every few minutes (locked: battery, network, its lines), and a
// notification locked in advance that the server sends if it hears nothing from the phone for 15 minutes
const OFF_MS = 15 * 60 * 1000, STAT_MAX = 4000;
const B64U = /^[A-Za-z0-9_-]+$/;
const BARK_WAIT = 3000;   // Bark's server answers in well under a second: past 3 the page's notification goes instead
const PUSH_HOSTS = /^(web\.push\.apple\.com|fcm\.googleapis\.com|updates\.push\.services\.mozilla\.com|[a-z0-9.-]+\.notify\.windows\.com)$/;
// Bark (an open-source iPhone app for notifications, with a sound): the iPhone gives its device key once, and the
// Android locks each notification the way Bark opens it (AES-256-GCM, key made from the link's key). The server only
// passes {device_key, ciphertext, iv} to Bark's server: the title, the text and the sound are inside the ciphertext.
// BARK_PLAIN goes beside it: iOS sometimes doesn't let Bark unlock a notification (it shows what came as it is), and
// Bark's server writes "Empty Message" when there's no text. Always the same words: nothing about what's inside.
const BARK_PLAIN = { title: 'محافظي', body: 'فيه إشعار جديد، بس الآيفون ملحقش يفتح قفله. افتح «محافظي» علشان تشوفه' };
const BARK_KEY = /^[A-Za-z0-9]{8,64}$/, BARK_IV = /^[A-Za-z0-9]{12}$/, BARK_CT = /^[A-Za-z0-9+/]+={0,2}$/, BARK_MAX = 10;
function barkItems(list) {
  if (!Array.isArray(list)) return [];
  return list.slice(0, BARK_MAX).filter(x => x && typeof x.c === 'string' && x.c.length < 4000 && BARK_CT.test(x.c) && typeof x.i === 'string' && BARK_IV.test(x.i));
}
/** Sends each locked notification to Bark; returns Bark's answer for each (200 = on its way, 0 = no answer). */
async function barkSend(env, device, items) {
  const url = (env.PUSH_TEST === '1' && env.BARK_URL ? env.BARK_URL : 'https://api.day.app') + '/push';
  return Promise.all(items.map(async it => {
    try {
      const r = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json; charset=utf-8' },
        body: JSON.stringify({ ...BARK_PLAIN, device_key: device, ciphertext: it.c, iv: it.i }), signal: AbortSignal.timeout(BARK_WAIT) });
      return r.status;
    } catch { return 0; }
  }));
}

const HEAD = '<meta name="robots" content="noindex,nofollow">' +
  '<meta name="referrer" content="no-referrer">' +
  '<meta name="apple-mobile-web-app-capable" content="yes">' +
  '<meta name="mobile-web-app-capable" content="yes">' +
  '<meta name="apple-mobile-web-app-title" content="محافظي">' +
  '<meta name="theme-color" content="#F4F5F2">' +
  '<link rel="apple-touch-icon" href="/icon.png">' +
  '<link rel="icon" href="/icon.png">' +
  '';

// The home-screen icon on the iPhone opens start_url only (no #, and its own storage, apart from Safari),
// so each link gets its own manifest that opens /v/<id>.<salt> (both public: the password is the secret).
const LINK = /^\/v\/([A-Za-z0-9_-]{16}\.[A-Za-z0-9_-]{22})$/;
const MLINK = /^\/m\/([A-Za-z0-9_-]{16}\.[A-Za-z0-9_-]{22})\.webmanifest$/;
const manifest = (start) => JSON.stringify({
  name: 'محافظي', short_name: 'محافظي', lang: 'ar', dir: 'rtl', id: start, start_url: start, scope: '/', display: 'standalone',
  background_color: '#F4F5F2', theme_color: '#F4F5F2',
  icons: [{ src: '/icon.png', sizes: '192x192', type: 'image/png' }]
});

const SECURITY = { 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer', 'X-Frame-Options': 'DENY' };

function json(o, status = 200) {
  return new Response(JSON.stringify(o), { status, headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', ...SECURITY } });
}
const enc = new TextEncoder();
const b64u = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const unb64u = s => { s = s.replace(/-/g, '+').replace(/_/g, '/'); while (s.length % 4) s += '='; return Uint8Array.from(atob(s), c => c.charCodeAt(0)); };
const cat = (...a) => { const o = new Uint8Array(a.reduce((s, x) => s + x.length, 0)); let i = 0; for (const x of a) { o.set(x, i); i += x.length; } return o; };
async function sha(s) { return b64u(await crypto.subtle.digest('SHA-256', enc.encode(s))); }
function bearer(req) { const a = req.headers.get('Authorization') || ''; return a.startsWith('Bearer ') ? a.slice(7).trim() : ''; }

/* ---------- Web Push (RFC 8291 payload encryption + RFC 8292 VAPID) ---------- */
async function hkdf(salt, ikm, info, len) {
  const k = await crypto.subtle.importKey('raw', ikm, 'HKDF', false, ['deriveBits']);
  return new Uint8Array(await crypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt, info }, k, len * 8));
}
export async function encryptPush(payload, p256dh, auth) {
  const ua = unb64u(p256dh), secret = unb64u(auth);
  const eph = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']);
  const as = new Uint8Array(await crypto.subtle.exportKey('raw', eph.publicKey));
  const uaKey = await crypto.subtle.importKey('raw', ua, { name: 'ECDH', namedCurve: 'P-256' }, false, []);
  const shared = new Uint8Array(await crypto.subtle.deriveBits({ name: 'ECDH', public: uaKey }, eph.privateKey, 256));
  const ikm = await hkdf(secret, shared, cat(enc.encode('WebPush: info\0'), ua, as), 32);
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const cek = await hkdf(salt, ikm, enc.encode('Content-Encoding: aes128gcm\0'), 16);
  const nonce = await hkdf(salt, ikm, enc.encode('Content-Encoding: nonce\0'), 12);
  const key = await crypto.subtle.importKey('raw', cek, 'AES-GCM', false, ['encrypt']);
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce }, key, cat(payload, new Uint8Array([2]))));
  const head = new Uint8Array(21); head.set(salt); new DataView(head.buffer).setUint32(16, 4096); head[20] = 65;
  return cat(head, as, ct);
}
async function vapid(env, endpoint) {
  const pub = unb64u(env.VAPID_PUBLIC);
  const jwk = { kty: 'EC', crv: 'P-256', x: b64u(pub.slice(1, 33)), y: b64u(pub.slice(33, 65)), d: env.VAPID_PRIVATE, ext: true };
  const key = await crypto.subtle.importKey('jwk', jwk, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
  const part = o => b64u(enc.encode(JSON.stringify(o)));
  const unsigned = part({ typ: 'JWT', alg: 'ES256' }) + '.' + part({ aud: new URL(endpoint).origin, exp: Math.floor(Date.now() / 1000) + 12 * 3600, sub: 'https://w.flashoneg.com' });
  const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, key, enc.encode(unsigned));
  return `vapid t=${unsigned}.${b64u(sig)}, k=${env.VAPID_PUBLIC}`;
}
function pushAllowed(env, endpoint) {
  try {
    const u = new URL(endpoint);
    if (env.PUSH_TEST === '1' && u.hostname === '127.0.0.1') return true;
    return u.protocol === 'https:' && PUSH_HOSTS.test(u.hostname);
  } catch { return false; }
}

/** One box per link: the locked copy, who may replace it, who may read it, and the phones to notify. */
export class Box extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.env = env;
    this.sql = ctx.storage.sql;
    this.tables();
    // the Android's ping is answered without waking this box up (no cost while it waits)
    try { ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong')); } catch {}
  }
  tables() {
    this.sql.exec('CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT)');
    this.sql.exec('CREATE TABLE IF NOT EXISTS part (n INTEGER PRIMARY KEY, b BLOB)');
    this.sql.exec('CREATE TABLE IF NOT EXISTS sub (endpoint TEXT PRIMARY KEY, p256dh TEXT, auth TEXT, at INTEGER)');
    this.sql.exec('CREATE TABLE IF NOT EXISTS cmd (n INTEGER PRIMARY KEY AUTOINCREMENT, b BLOB, at INTEGER)');
  }
  /** Is the Android's line open and did it ping lately. */
  live() {
    const now = Date.now();
    return this.ctx.getWebSockets('phone').some(ws => {
      let a = {}; try { a = ws.deserializeAttachment() || {}; } catch {}
      let t = a.at || 0;
      try { const r = this.ctx.getWebSocketAutoResponseTimestamp(ws); if (r) t = Math.max(t, r.getTime()); } catch {}
      return now - t < LIVE_MS;
    });
  }
  /** The last time the Android was heard from: any request with its token, or a ping on its line. */
  lastSeen() {
    let t = +(this.meta('seen') || 0);
    for (const ws of this.ctx.getWebSockets('phone')) {
      try { const a = ws.deserializeAttachment() || {}; if (a.at) t = Math.max(t, a.at); } catch {}
      try { const r = this.ctx.getWebSocketAutoResponseTimestamp(ws); if (r) t = Math.max(t, r.getTime()); } catch {}
    }
    return t;
  }
  offMs() { return this.env.PUSH_TEST === '1' && +this.env.OFF_MS > 0 ? +this.env.OFF_MS : OFF_MS; }

  /**
   * One notification to the iPhone, once: Bark first (with the sound), else the page's (Web Push). [page]: the other way
   * round, for the answer to something asked from the page (no cashier sound to lose, and iOS sometimes doesn't let Bark
   * unlock its notification: BARK_PLAIN came instead of why a transfer was refused). For the log: what each answered.
   */
  async notify(body, bk, page = false) {
    const r = { subs: 0, sent: 0, codes: [], bark: [], barkOk: false };
    for (const way of page ? ['toPage', 'toBark'] : ['toBark', 'toPage']) {
      Object.assign(r, way === 'toPage' ? await this.toPage(body) : await this.toBark(bk));
      if (r.sent > 0 || r.barkOk) break;   // the other way too would be the same one twice
    }
    return r;
  }
  async toBark(bk) {
    const dev = this.meta('bark');
    const bark = dev && bk.length ? await barkSend(this.env, dev, bk) : [];
    return { bark, barkOk: bark.length > 0 && bark.every(c => c === 200) };
  }
  async toPage(body) {
    const subs = this.sql.exec('SELECT endpoint, p256dh, auth FROM sub').toArray();
    let sent = 0; const codes = [];
    await Promise.all(subs.map(async s => {
      try {
        const r = await fetch(s.endpoint, { method: 'POST', body: await encryptPush(body, s.p256dh, s.auth), headers: {
          'Content-Encoding': 'aes128gcm', 'Content-Type': 'application/octet-stream', TTL: '86400', Urgency: 'high',
          Authorization: await vapid(this.env, s.endpoint) } });
        codes.push(r.status);
        if (r.status === 404 || r.status === 410) this.sql.exec('DELETE FROM sub WHERE endpoint=?', s.endpoint);
        else if (r.ok) sent++;
      } catch { codes.push(0); }
    }));
    return { subs: subs.length, sent, codes };
  }

  /** Nothing from the Android for 15 minutes: send the notification it locked for this, once, until it's back. */
  async alarm() {
    const w = this.meta('offw');
    if (!w || this.meta('offAt')) return;
    const seen = this.lastSeen(), now = Date.now(), wait = this.offMs();
    if (now - seen < wait) { await this.ctx.storage.setAlarm(seen + wait); return; }
    let bk = []; try { bk = barkItems(JSON.parse(this.meta('offb') || '[]')); } catch {}
    let body; try { body = unb64u(w); } catch { return; }
    const r = await this.notify(body, bk);
    this.setMeta('offAt', now);
    console.log('off', JSON.stringify({ quiet: Math.round((now - seen) / 1000), subs: r.subs, sent: r.sent, codes: r.codes, bark: r.bark }));
  }

  webSocketMessage(ws, msg) { if (msg === 'ping') try { ws.send('pong'); } catch {} }
  webSocketClose(ws, code) { try { ws.close(code, 'bye'); } catch {} }
  webSocketError(ws) { try { ws.close(1011, 'error'); } catch {} }
  meta(k) { const r = this.sql.exec('SELECT v FROM meta WHERE k=?', k).toArray()[0]; return r ? r.v : null; }
  setMeta(k, v) { this.sql.exec('INSERT OR REPLACE INTO meta (k, v) VALUES (?, ?)', k, String(v)); }

  /** The viewer proves it has the password (proof = sha256(key + "sub")). Wrong tries are counted. */
  async viewerOk(req) {
    const want = this.meta('sub');
    if (!want) return { res: json({ error: 'gone' }, 404) };
    const now = Date.now(), from = +(this.meta('failFrom') || 0), fails = +(this.meta('fails') || 0);
    if (fails >= TRIES && now - from < LOCK_MS) return { res: json({ error: 'wait', wait: LOCK_MS - (now - from) }, 429) };
    if (await sha(req.headers.get('X-Sub') || '') === want) { if (fails) { this.setMeta('fails', 0); } return {}; }
    if (now - from >= LOCK_MS) { this.setMeta('failFrom', now); this.setMeta('fails', 1); } else this.setMeta('fails', fails + 1);
    return { res: json({ error: 'password' }, 403) };
  }

  async fetch(req) {
    const url = new URL(req.url);
    const tail = (url.pathname.match(/\/(sub|push|cmd|ws|bark|stat)$/) || [])[1] || '';

    const sub = tail === 'sub', push = tail === 'push', bark = tail === 'bark';
    const ask = tail === 'cmd' && req.method === 'POST';   // the iPhone asks the Android for a transfer

    if ((req.method === 'GET' && !tail) || sub || ask || bark) {
      const v = await this.viewerOk(req);
      if (v.res) return v.res;
      if (bark) {
        // the iPhone turns Bark on (its device key + a test notification it locked itself) or off
        if (req.method === 'DELETE') { this.sql.exec('DELETE FROM meta WHERE k=?', 'bark'); return json({ ok: true }); }
        if (req.method !== 'POST') return json({ error: 'method' }, 405);
        const b = await req.json().catch(() => null);
        const test = barkItems(b && [b.test]);
        if (!b || typeof b.device !== 'string' || !BARK_KEY.test(b.device) || !test.length) return json({ error: 'bad' }, 400);
        const [code] = await barkSend(this.env, b.device, test);
        if (code === 200) this.setMeta('bark', b.device);
        console.log('bark', JSON.stringify({ code }));
        return json({ ok: code === 200, code });
      }
      if (ask) {
        const body = new Uint8Array(await req.arrayBuffer());
        if (body.length < 30 || body.length > CMD_SIZE || body[0] !== 3) return json({ error: 'bad' }, 400);
        const now = Date.now();
        this.sql.exec('DELETE FROM cmd WHERE at < ?', now - CMD_TTL);
        this.sql.exec('INSERT INTO cmd (b, at) VALUES (?, ?)', body.buffer, now);
        this.sql.exec('DELETE FROM cmd WHERE n NOT IN (SELECT n FROM cmd ORDER BY n DESC LIMIT ?)', CMD_MAX);
        let told = 0;
        for (const ws of this.ctx.getWebSockets('phone')) { try { ws.send('cmd'); told++; } catch {} }
        const live = this.live();
        console.log('cmd', JSON.stringify({ live, told }));   // the log only: no content (it's locked anyway)
        return json({ ok: true, live });
      }
      if (sub) {
        if (req.method === 'POST') {
          const s = await req.json().catch(() => null);
          if (!s || typeof s.endpoint !== 'string' || !s.keys || !s.keys.p256dh || !s.keys.auth || !pushAllowed(this.env, s.endpoint)) return json({ error: 'bad' }, 400);
          this.sql.exec('INSERT OR REPLACE INTO sub (endpoint, p256dh, auth, at) VALUES (?, ?, ?, ?)', s.endpoint, s.keys.p256dh, s.keys.auth, Date.now());
          this.sql.exec('DELETE FROM sub WHERE endpoint NOT IN (SELECT endpoint FROM sub ORDER BY at DESC LIMIT ?)', MAX_SUBS);
          return json({ ok: true });
        }
        if (req.method === 'DELETE') {
          const s = await req.json().catch(() => ({}));
          this.sql.exec('DELETE FROM sub WHERE endpoint=?', String(s.endpoint || ''));
          return json({ ok: true });
        }
        return json({ error: 'method' }, 405);
      }
      const at = this.meta('at');
      const live = this.live() ? '1' : '0';   // the iPhone shows whether the Android is on the line right now (else it wakes it with an SMS)
      const bk = this.meta('bark') ? '1' : '0';   // Bark is on (the iPhone shows its setup or not)
      // «حالة الأندرويد»: its last state (locked, opened on the iPhone) and when it was last heard from
      const dev = { 'X-Stat': this.meta('stat') || '', 'X-Seen': String(this.lastSeen() || '') };
      if (url.searchParams.get('since') === at) return new Response(null, { status: 204, headers: { 'Cache-Control': 'no-store', 'X-At': at, 'X-Live': live, 'X-Bark': bk, ...dev } });
      const parts = this.sql.exec('SELECT b FROM part ORDER BY n').toArray().map(r => new Uint8Array(r.b));
      return new Response(cat(...parts), { headers: { 'Content-Type': 'application/octet-stream', 'Cache-Control': 'no-store', 'X-At': at, 'X-Live': live, 'X-Bark': bk, ...dev, ...SECURITY } });
    }

    // from here on: only the Android phone that made the link
    const tok = bearer(req);
    if (tok.length < 20) return json({ error: 'token' }, 401);
    const h = await sha(tok);
    const owner = this.meta('tok');
    if (owner && owner !== h) return json({ error: 'token' }, 403);
    if (owner) this.setMeta('seen', Date.now());   // heard from the Android (for «حالة الأندرويد» and the 15-minute alarm)

    if (tail === 'stat') {
      // {s: its state, locked (version 4), w + b: the "off the internet" notification, locked for the page and for Bark}
      if (!owner) return json({ error: 'gone' }, 404);
      if (req.method !== 'POST') return json({ error: 'method' }, 405);
      const j = await req.json().catch(() => null);
      if (!j || typeof j.s !== 'string' || j.s.length > STAT_MAX || !B64U.test(j.s)) return json({ error: 'bad' }, 400);
      const now = Date.now();
      this.setMeta('stat', j.s);
      const w = typeof j.w === 'string' && j.w.length < STAT_MAX && B64U.test(j.w) ? j.w : '';
      if (w) {
        this.setMeta('offw', w); this.setMeta('offb', JSON.stringify(barkItems(j.b)));
        await this.ctx.storage.setAlarm(now + this.offMs());
      } else {
        this.sql.exec("DELETE FROM meta WHERE k IN ('offw', 'offb')");
        await this.ctx.storage.deleteAlarm();
      }
      // the phone was off the internet and the iPhone was told: the phone says it's back
      const back = +(this.meta('offAt') || 0);
      if (back) this.sql.exec("DELETE FROM meta WHERE k='offAt'");
      // requests waiting (a setting changed from the iPhone): the phone fetches them even with transfers off
      const cmds = this.sql.exec('SELECT COUNT(*) AS n FROM cmd WHERE at >= ?', now - CMD_TTL).toArray()[0].n;
      return json({ ok: true, back, cmds });
    }

    if (tail === 'ws') {
      // the quiet line: the Android keeps it open, and hears "cmd" the moment a request lands
      if ((req.headers.get('Upgrade') || '').toLowerCase() !== 'websocket') return json({ error: 'upgrade' }, 426);
      if (!owner) return json({ error: 'gone' }, 404);
      const old = this.ctx.getWebSockets('phone');
      for (const w of old.slice(0, Math.max(0, old.length - 2))) try { w.close(1000, 'new'); } catch {}
      const pair = new WebSocketPair();
      this.ctx.acceptWebSocket(pair[1], ['phone']);
      pair[1].serializeAttachment({ at: Date.now() });
      return new Response(null, { status: 101, webSocket: pair[0] });
    }

    if (tail === 'cmd') {
      if (!owner) return json({ error: 'gone' }, 404);
      this.sql.exec('DELETE FROM cmd WHERE at < ?', Date.now() - CMD_TTL);
      if (req.method === 'GET') {
        const rows = this.sql.exec('SELECT n, b FROM cmd ORDER BY n').toArray();
        return json({ cmds: rows.map(r => ({ n: r.n, b: b64u(r.b) })) });
      }
      if (req.method === 'DELETE') {
        this.sql.exec('DELETE FROM cmd WHERE n <= ?', +(url.searchParams.get('upto') || 0));
        return json({ ok: true });
      }
      return json({ error: 'method' }, 405);
    }

    if (req.method === 'DELETE') {
      if (owner) {
        for (const w of this.ctx.getWebSockets()) try { w.close(1000, 'gone'); } catch {}
        await this.ctx.storage.deleteAlarm();
        await this.ctx.storage.deleteAll(); this.tables();
      }
      return json({ ok: true });
    }

    if (push && req.method === 'POST') {
      if (!owner) return json({ error: 'gone' }, 404);
      // {w: the web push notification (locked), b: the same ones locked for Bark, p: 1 = the page's before Bark's}, or (older apps) the locked bytes alone
      let body, bk = [], page = false;
      if ((req.headers.get('Content-Type') || '').includes('json')) {
        const j = await req.json().catch(() => null);
        if (!j || typeof j.w !== 'string') return json({ error: 'bad' }, 400);
        try { body = unb64u(j.w); } catch { return json({ error: 'bad' }, 400); }
        bk = barkItems(j.b); page = j.p === 1;
      } else body = new Uint8Array(await req.arrayBuffer());
      if (body.length < 30 || body.length > 3000 || body[0] !== 2) return json({ error: 'bad' }, 400);
      const t0 = Date.now();
      const r = await this.notify(body, bk, page);
      // the log only: how the Android caught the SMS, how many seconds late, what Apple/Google/Bark answered and how fast (no content)
      console.log('push', JSON.stringify({ via: req.headers.get('X-Via') || '', lag: +(req.headers.get('X-Lag') || 0), diag: req.headers.get('X-Diag') || '', subs: r.subs, sent: r.sent, codes: r.codes, bark: r.bark, ms: Date.now() - t0 }));
      return json({ ok: true, sent: r.sent, bark: r.barkOk });
    }

    if (req.method === 'PUT') {
      const body = new Uint8Array(await req.arrayBuffer());
      const proof = req.headers.get('X-Sub') || '';
      if (body.length < 30 || body.length > MAX || body[0] !== 1 || proof.length < 20) return json({ error: 'bad' }, 400);
      const at = String(Date.now()), ph = await sha(proof);
      this.ctx.storage.transactionSync(() => {
        this.sql.exec('DELETE FROM part');
        for (let i = 0, n = 0; i < body.length; i += CHUNK, n++) this.sql.exec('INSERT INTO part (n, b) VALUES (?, ?)', n, body.slice(i, i + CHUNK).buffer);
        if (!owner) this.setMeta('tok', h);
        this.setMeta('sub', ph);
        this.setMeta('at', at);
      });
      console.log('put', req.headers.get('X-Diag') || '');   // the log only: the phone's state (no numbers)
      return json({ ok: true, at });
    }
    return json({ error: 'method' }, 405);
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const p = url.pathname;

    const m = p.match(/^\/api\/s\/([^/]+)(\/sub|\/push|\/cmd|\/ws|\/bark|\/stat)?$/);
    if (m) {
      if (!ID.test(m[1])) return json({ error: 'id' }, 404);
      return env.BOX.get(env.BOX.idFromName(m[1])).fetch(req);
    }
    if (p === '/api/key') return json({ key: env.VAPID_PUBLIC || null });
    if (p.startsWith('/api/')) return json({ error: 'not found' }, 404);

    if (p === '/sw.js') return new Response(SW, { headers: { 'Content-Type': 'text/javascript; charset=utf-8', 'Cache-Control': 'no-cache', ...SECURITY } });
    if (p === '/icon.png') return new Response(ICON, { headers: { 'Content-Type': 'image/png', 'Cache-Control': 'public, max-age=86400' } });
    const ml = p.match(MLINK);
    if (p === '/manifest.webmanifest' || ml) return new Response(manifest(ml ? '/v/' + ml[1] : '/'), { headers: { 'Content-Type': 'application/manifest+json', 'Cache-Control': 'public, max-age=3600' } });

    const lk = p.match(LINK);
    if (p === '/' || p === '/index.html' || lk) {
      const page = await env.ASSETS.fetch(new Request(new URL('/', url), { method: 'GET' }));
      const mf = '<link rel="manifest" href="' + (lk ? '/m/' + lk[1] + '.webmanifest' : '/manifest.webmanifest') + '">';
      const res = new HTMLRewriter().on('head', { element(e) {
        e.prepend('<base href="/">', { html: true });          // fonts/… stay at the root under /v/…
        e.append(HEAD + mf + VIEW, { html: true });
      } }).transform(page);
      return new Response(res.body, { headers: { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-cache', ...SECURITY } });
    }
    return env.ASSETS.fetch(req);
  }
};
