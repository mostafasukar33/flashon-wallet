/* اختبار السيرفر على الجهاز: node server/test/api.js (بيشغّل wrangler dev لوحده)
   بيقفل الحساب بالباسورد زي Sync.kt بالظبط ويرفعه، ويجرب الإشعارات على خدمة push تجريبية،
   ويفتح اللينك في متصفح بمقاس آيفون ويتأكد إن الباسورد مطلوب والأرقام ظاهرة ومفيش تعديل. */
const {spawn} = require('child_process'), path = require('path'), crypto = require('crypto'), zlib = require('zlib'), http = require('http');
const ece = require('http_ece');
const PORT = 8798, U = `http://127.0.0.1:${PORT}`, ROUNDS = 150000;
let pass = 0, fail = 0;
const eq = (name, got, want) => { const ok = JSON.stringify(got) === JSON.stringify(want); ok ? pass++ : fail++; console.log((ok ? '  ✔ ' : '  ✖ ') + name + (ok ? '' : `\n     المتوقع: ${JSON.stringify(want)}\n     اللي طلع: ${JSON.stringify(got)}`)); };
const b64 = b => Buffer.from(b).toString('base64url');

/* نفس Sync.kt */
const link = (pw) => { const id = b64(crypto.randomBytes(12)), salt = crypto.randomBytes(16), key = crypto.pbkdf2Sync(pw, salt, ROUNDS, 32, 'sha256');
  return {id, salt: b64(salt), key, proof: b64(crypto.createHash('sha256').update(Buffer.concat([key, Buffer.from('sub')])).digest()), tok: b64(crypto.randomBytes(24))}; };
function seal(key, version, buf) {
  const iv = crypto.randomBytes(12), c = crypto.createCipheriv('aes-256-gcm', key, iv);
  return Buffer.concat([Buffer.from([version]), iv, c.update(buf), c.final(), c.getAuthTag()]);
}
function unseal(key, b) { const d = crypto.createDecipheriv('aes-256-gcm', key, b.subarray(1, 13)); d.setAuthTag(b.subarray(b.length - 16)); return Buffer.concat([d.update(b.subarray(13, b.length - 16)), d.final()]); }
const snap = (key, balance) => seal(key, 1, zlib.gzipSync(Buffer.from(JSON.stringify(sample(balance)))));
const MONTH = (() => { const d = new Date(Date.now() - 3600000); return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0'); })();   // the sample transaction's month
const sample = (balance) => ({ t: Date.now() - 120000, data: {
  version: '1.50', versionCode: 50, permission: true, txNotify: true, lines: {}, noLine: false,
  settings: {monthReceive: 200000, monthSend: 200000, daySend: 60000, dayReceiveOn: false, dayReceive: 60000, feesCount: true},
  months: [MONTH],
  now: [{w: 'vf', p: 'vf', own: '01000000000', label: 'فودافون كاش', hasData: true, balance, lastTime: Date.now(), monthReceived: 7000, monthSent: 500, daySent: 0, dayReceived: 0, receiveLeft: 193000, sendLeftMonth: 199500, sendLeftDay: 60000, receiveLeftDay: null, canSendNow: balance, locked: 0, limits: {monthReceive: 200000, monthSend: 200000, daySend: 60000, own: false}}],
  summaries: {[MONTH]: {vf: {inTotal: 7000, outTotal: 500, fees: 0, count: 2, start: 0, end: balance, received: 7000, sent: 500}}},
  txs: [{id: 'a1', w: 'vf', p: 'vf', type: 'in', kind: 'استلام', amount: 7000, fee: 0, balance, phone: '01011112222', name: 'تجربة', smsName: 'تجربة', time: Date.now() - 3600000, how: 'words'}],
  unknown: [], bodies: {a1: 'رسالة تجربة: تم استلام مبلغ 7000 جنيه'},
  sms: {lines: [{sub: 3, unread: 1}, {sub: 5, unread: 0}], msgs: [
    [11, 'VF-Cash', '', 'تم استلام مبلغ 7000 جنيه من رقم 01011112222', Date.now() - 60000, 0, 3, 0, 'w'],
    [12, '+201099990000', 'أحمد', 'تمام وصلت', Date.now() - 120000, 1, 5, 1, 'p'],
    [13, 'CIB', '', 'Your OTP is 482913', Date.now() - 180000, 0, 3, 1, 'o'],
    [11, 'VF-Cash', '', 'رسالة أقدم على خط 1', Date.now() - 3600000, 0, 3, 1, 'w']]},
  phoneLines: [{key: 's3', n: '1', wallets: ['vf'], own: ['01000000000']}, {key: 's5', n: '2', wallets: ['vf'], own: ['01000000001']}],
  relay: {codes: true, people: true, svc: false, calls: true, bat: true, chg: true, sig: true, net: true, apps: [], callPerm: true, listen: true, seen: [{p: 'com.whatsapp', n: 'WhatsApp'}]},
  xfer: {ready: true, remote: true, busy: false, smsApp: true, accounts: [{w: 'vfs3', label: 'فودافون كاش – خط 1', n: '1', own: '01000000000', can: balance, bal: balance}, {w: 'vfs5', label: 'فودافون كاش – خط 2', n: '2', own: '01000000001', can: 900, bal: 900}], list: []}
}});

/* طلب التحويل من الآيفون: نفس view.html (نسخة 3، ومربوط بالاستخدام ده) */
const AAD = Buffer.from('flashon-cmd-v3');
function sealCmd(key, obj) { const iv = crypto.randomBytes(12), c = crypto.createCipheriv('aes-256-gcm', key, iv); c.setAAD(AAD); return Buffer.concat([Buffer.from([3]), iv, c.update(JSON.stringify(obj)), c.final(), c.getAuthTag()]); }
function openCmd(key, b) { const d = crypto.createDecipheriv('aes-256-gcm', key, b.subarray(1, 13)); d.setAAD(AAD); d.setAuthTag(b.subarray(b.length - 16)); return JSON.parse(Buffer.concat([d.update(b.subarray(13, b.length - 16)), d.final()])); }

/* الخط الهادي بتاع الأندرويد (WebSocket بتوكن الموبايل، زي Ws.kt) */
function wsOpen(port, path, tok) {
  return new Promise((ok, no) => {
    const req = http.request({host: '127.0.0.1', port, path, headers: {Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Key': crypto.randomBytes(16).toString('base64'), 'Sec-WebSocket-Version': '13', Authorization: 'Bearer ' + tok}});
    req.on('response', r => no(new Error('status ' + r.statusCode)));
    req.on('upgrade', (res, sock, head) => {
      let buf = head || Buffer.alloc(0); const q = [], waiters = [];
      sock.on('data', d => {
        buf = Buffer.concat([buf, d]);
        for (;;) {
          if (buf.length < 2) break;
          let len = buf[1] & 127, off = 2;
          if (len === 126) { if (buf.length < 4) break; len = buf.readUInt16BE(2); off = 4; }
          if (buf.length < off + len) break;
          const op = buf[0] & 15, text = buf.subarray(off, off + len).toString(); buf = buf.subarray(off + len);
          if (op === 1) { const w = waiters.shift(); w ? w(text) : q.push(text); }
        }
      });
      const send = t => { const b = Buffer.from(t), m = crypto.randomBytes(4); sock.write(Buffer.concat([Buffer.from([0x81, 0x80 | b.length]), m, Buffer.from(b.map((x, i) => x ^ m[i % 4]))])); };
      ok({send, next: () => new Promise((r, j) => { if (q.length) return r(q.shift()); waiters.push(r); setTimeout(() => j(new Error('مفيش رد')), 5000); }),
        close: () => { try { sock.write(Buffer.from([0x88, 0x80, 1, 2, 3, 4])); } catch (e) {} sock.end(); }});
    });
    req.on('error', no); req.end();
  });
}

/* صفحة الأندرويد: نفس index.html، والموبايل متمثّل بكائن بيسجّل اللي اتطلب منه */
async function androidPage(br) {
  console.log('\nصفحة الأندرويد');
  const d = sample(8713.7).data, now = Date.now(); delete d.bodies; delete d.sms;
  d.txs = Array.from({length: 130}, (_, i) => ({...d.txs[0], id: 't' + i, name: 'عميل ' + i, amount: 100 + i, time: now - 60000 - i * 1000}));
  Object.assign(d, {batteryOk: true, notifOk: true, watch: true, notes: {line: false, watch: 3, tx: 4, limits: 4}, hold: {n: 0, at: 0, held: false}, listen: {on: false}, update: {available: false},
    smsApp: {on: true, can: true, unread: 1, ch: 4, lines: [{sub: 3, unread: 1}, {sub: 5, unread: 0}]}, sync: {on: true, link: 'https://w.example.com/v/x.y', last: now, error: null}});
  Object.assign(d.xfer, {perm: true, phone: true, acc: true, need: '', lost: false, code: '*9*7*{n}*{a}#', def: '*9*7*{n}*{a}#', lk: 'on', sec: true, xq: 'bad', xqOn: true, xqReady: true, hold: false});
  const ctx = await br.newContext({viewport: {width: 360, height: 740}, isMobile: true, hasTouch: true}), pg = await ctx.newPage(), errs = []; pg.on('pageerror', e => errs.push(String(e))); pg.setDefaultTimeout(5000);
  await pg.addInitScript(o => { window.DATA = o; window.CALLS = [];
    const b = {viewOnly: false, getData: () => JSON.stringify(DATA), getCached: () => '', refresh: () => setTimeout(() => App.setData(JSON.stringify(DATA)), 10), getBody: () => '', loadThreads: () => setTimeout(() => App.onThreads(JSON.stringify({unread: 1, lines: DATA.smsApp.lines, threads: []})), 10)};
    window.Android = new Proxy(b, {get: (t, p) => p in t ? t[p] : (...a) => { CALLS.push(String(p)); }}); }, d);
  await pg.goto('file://' + require('path').join(__dirname, '../../app/src/main/assets/web/index.html')); await pg.waitForTimeout(400);
  const tab = async t => { await pg.click('#nav [data-act=tab][data-t=' + t + ']'); await pg.waitForTimeout(200); };
  const put = async f => { await pg.evaluate(f); await pg.evaluate(() => App.reload()); await pg.waitForTimeout(150); };
  const called = n => pg.evaluate(x => CALLS.includes(x), n);
  eq('الشريط اللي تحت على الأندرويد', (await pg.locator('#nav [data-act=tab]').evaluateAll(x => x.map(e => e.dataset.t))).join(','), 'home,txs,sms,settings');
  eq('كل حاجة شغالة: مفيش ولا تنبيه في الرئيسية', await pg.locator('#app .alert, #app .minibat').count(), 0);
  eq('… والإعدادات بتقول كده', await (async () => { await tab('settings'); return (await pg.innerText('#app')).includes('كل حاجة شغالة'); })(), true);
  eq('الرجوع من أي مكان بيرجع للرئيسية، ومن الرئيسية بيقفل التطبيق', await pg.evaluate(() => [App.back(), !!document.getElementById('wallets'), App.back()].join('/')), 'true/true/false');
  // the switch went off: named, one alert, and the button opens the right page
  await put(() => { Object.assign(DATA.xfer, {acc: false, ready: false, need: 'off', lost: true}); DATA.batteryOk = false; });
  eq('«التحويل التلقائي» اتقفل: تنبيه واحد باسمه، والباقي في الإعدادات', await pg.locator('#app .alert').count() + '/' + /«التحويل التلقائي» اتقفل[\s\S]*وفيه كمان/.test(await pg.innerText('#app .alert')), '1/true');
  await pg.click('#app .alert [data-act=accset]');
  eq('… وزرار «صلّحه» بيفتح إمكانية الوصول', await called('openAccessibility'), true);
  await tab('settings');
  eq('… والإعدادات فيها الحاجتين الناقصين بس', await pg.locator('#checks .chk').count(), 2);
  await tab('home'); await pg.click('#app .alert [data-act=accno]');
  eq('… و✕ بتقول للموبايل ميفكّرنيش', await called('accDismiss'), true);
  await put(() => { Object.assign(DATA.xfer, {acc: false, ready: false, need: 'stuck', lost: true}); });
  eq('«التحويل التلقائي» مفتوح بس واقف: بيقول كده', (await pg.innerText('#app .alert')).includes('مفتوح بس واقف'), true);
  // turned on while the transfer's sheet is open: its alert goes, and what was typed stays
  await pg.click('[data-act=xfer]'); await pg.waitForTimeout(300);
  for (const k of '01012345678') await pg.click('#sheet .xpad [data-act=xk][data-d="' + k + '"]');
  // «صلّحه» was already tapped above and the switch is still not working: the help for «إعداد مقيّد» shows under it
  eq('دوست «صلّحه» ولسه مقفول: شاشة التحويل بتقول الناقص، وتحته حل «إعداد مقيّد»', await pg.locator('#sheet .alert').count() + '/' + /مفتوح بس واقف[\s\S]*Restricted setting/.test(await pg.innerText('#sheet')), '2/true');
  await put(() => { Object.assign(DATA.xfer, {acc: true, ready: true, need: '', lost: false}); DATA.batteryOk = true; });
  eq('اتفتح وشاشة التحويل مفتوحة: التنبيه بيروح والرقم بيفضل', [await pg.locator('#sheet .alert').count(), await pg.innerText('#xf_tov')].join('/'), '0/01012345678');
  await pg.evaluate(() => document.getElementById('sheetBg').click()); await pg.waitForTimeout(300);
  // every page of the settings opens, and goes back to the settings
  await tab('settings'); const secs = [];
  for (const s of await pg.locator('.menu [data-act=sec]').evaluateAll(x => x.map(e => e.dataset.s))) {
    await pg.click('.menu [data-act=sec][data-s=' + s + ']'); await pg.waitForTimeout(100);
    secs.push(s + (await pg.locator('.back').count()) + (await pg.locator('#app .card, #app .menu').count() > 0 ? '+' : '-'));
    await pg.click('.back'); await pg.waitForTimeout(100);
  }
  eq('كل صفحات الإعدادات بتفتح وترجع', secs.join(','), 'wal1+,xf1+,iph1+,not1+,run1+,app1+');
  // a sample notification to the iPhone: one at a time, and the screen says who took it
  await pg.click('.menu [data-act=sec][data-s=iph]'); await pg.click('[data-act=iptest]'); await pg.waitForTimeout(100);
  eq('زرار تجربة إشعار الآيفون بيبعت، ومقفول لحد ما الرد ييجي', [await called('testIphone'), await pg.isDisabled('[data-act=iptest]')], [true, true]);
  const tst = async r => { await pg.evaluate(x => App.onIphoneTest(x), r); return pg.innerText('#ipTestMsg'); };
  eq('… وبيقول وصل لمين أو موصلش ليه', [/Bark استلمها/.test(await tst('bark')), /الإشعار العادي/.test(await tst('page')), /مفيش آيفون استلمها/.test(await tst('none')), /على النت/.test(await tst('net')), /err 500/.test(await tst('err 500'))], [true, true, true, true, true]);
  eq('… والزرار بيرجع يشتغل', await pg.isDisabled('[data-act=iptest]'), false);
  await pg.click('.back'); await pg.waitForTimeout(100);
  // a long month is drawn a piece at a time, and the same account again isn't drawn again
  await tab('txs');
  const rows = () => pg.locator('#list .tx').count(); const r1 = await rows(); await pg.click('[data-act=more]'); await pg.waitForTimeout(150);
  eq('قايمة طويلة بتتعرض حتة حتة', r1 + '/' + await rows(), '40/100');
  await pg.fill('#q', 'عميل 129'); await pg.waitForTimeout(300);
  eq('البحث بيدوّر في الكل مش اللي ظاهر بس', await rows(), 1);
  await put(() => { DATA.now[0].balance = 7777; });
  eq('بيانات جديدة وانت بتكتب مبتمسحش الكلام', await pg.inputValue('#q'), 'عميل 129');
  await pg.evaluate(() => document.activeElement.blur()); await pg.waitForTimeout(200); await tab('home');
  await put(() => { document.getElementById('wallets').dataset.mark = '1'; });
  const same = await pg.locator('#wallets[data-mark]').count(); await put(() => { DATA.now[0].balance = 6666; });
  eq('نفس الحساب تاني مبيرسمش الشاشة من جديد، والجديد بيترسم', same + '/' + await pg.locator('#wallets[data-mark]').count() + '/' + (await pg.innerText('#wallets')).includes('6,666'), '1/0/true');
  await put(() => { DATA.smsApp = {on: false, can: true}; });
  eq('من غير ما يكون تطبيق الرسايل: مفيش «الرسايل» تحت', await pg.locator('#nav [data-act=tab]').count(), 3);
  eq('مفيش أخطاء في صفحة الأندرويد', errs, []);
  await ctx.close();
}

(async () => {
  // مفاتيح VAPID تجريبية
  const vk = crypto.generateKeyPairSync('ec', {namedCurve: 'prime256v1'}).privateKey.export({format: 'jwk'});
  const VPUB = b64(Buffer.concat([Buffer.from([4]), Buffer.from(vk.x, 'base64url'), Buffer.from(vk.y, 'base64url')]));
  // خدمة push تجريبية (مكان سيرفرات أبل)
  const got = []; let status = 201, bstatus = 200, bdelay = 0;   // bstatus / bdelay: Bark's server (/bark/…), and how slow it answers
  const ps = http.createServer((q, r) => { const b = []; q.on('data', d => b.push(d)); q.on('end', () => { got.push({path: q.url, h: q.headers, body: Buffer.concat(b)});
    const bk = q.url.startsWith('/bark'); setTimeout(() => { try { r.writeHead(bk ? bstatus : status); r.end(); } catch (e) {} }, bk ? bdelay : 0); }); });
  await new Promise(r => ps.listen(0, '127.0.0.1', r));
  const PS = `http://127.0.0.1:${ps.address().port}`;

  const w = spawn('npx', ['wrangler', 'dev', '--port', String(PORT), '--ip', '127.0.0.1', '--persist-to', '/tmp/wallet-test-' + Date.now(),
    '--var', 'VAPID_PUBLIC:' + VPUB, '--var', 'VAPID_PRIVATE:' + vk.d, '--var', 'PUSH_TEST:1', '--var', 'OFF_MS:2500', '--var', 'BARK_URL:' + PS + '/bark'], {cwd: path.join(__dirname, '..'), stdio: 'pipe', detached: true});
  let log = ''; w.stdout.on('data', d => log += d); w.stderr.on('data', d => log += d);
  try {
    for (let i = 0; i < 90 && !log.includes('Ready on'); i++) await new Promise(r => setTimeout(r, 500));
    if (!log.includes('Ready on')) throw new Error('wrangler مقامش:\n' + log);

    const L = link('secret123');
    const S = U + '/api/s/' + L.id, phone = (t = L.tok) => ({authorization: 'Bearer ' + t, 'x-sub': L.proof});
    const viewer = (p = L.proof) => ({'x-sub': p});
    console.log('الرفع والباسورد');
    eq('لينك جديد مفيهوش حاجة', (await fetch(S, {headers: viewer()})).status, 404);
    eq('رقم لينك غلط', (await fetch(U + '/api/s/abc')).status, 404);
    eq('رفع من غير مفتاح الموبايل', (await fetch(S, {method: 'PUT', body: snap(L.key, 1)})).status, 401);
    eq('أول رفع بيحجز اللينك', (await fetch(S, {method: 'PUT', headers: phone(), body: snap(L.key, 8713.7)})).status, 200);
    eq('موبايل تاني ميقدرش يكتب فوقه', (await fetch(S, {method: 'PUT', headers: phone(b64(crypto.randomBytes(24))), body: snap(L.key, 1)})).status, 403);
    eq('ولا يمسحه', (await fetch(S, {method: 'DELETE', headers: phone(b64(crypto.randomBytes(24)))})).status, 403);
    eq('اللينك لوحده مبيفتحش حاجة', (await fetch(S)).status, 403);
    const wrong = link('wrongpass'); wrong.salt = L.salt;
    const wrongProof = b64(crypto.createHash('sha256').update(Buffer.concat([crypto.pbkdf2Sync('wrongpass', Buffer.from(L.salt, 'base64url'), ROUNDS, 32, 'sha256'), Buffer.from('sub')])).digest());
    eq('باسورد غلط مبيفتحش', (await fetch(S, {headers: viewer(wrongProof)})).status, 403);
    const g = await fetch(S, {headers: viewer()}), atv = g.headers.get('x-at'), blob = Buffer.from(await g.arrayBuffer());
    eq('الباسورد الصح بيفتح', g.status, 200);
    eq('اللي نزل هو اللي اترفع', JSON.parse(zlib.gunzipSync(unseal(L.key, blob))).data.now[0].balance, 8713.7);
    eq('السيرفر شايف بايتات مقفولة بس', blob.includes(Buffer.from('8713')), false);
    eq('لو مفيش جديد بيرد فاضي', (await fetch(S + '?since=' + atv, {headers: viewer()})).status, 204);
    const big = Buffer.alloc(2_500_000); crypto.randomFillSync(big); big[0] = 1;
    eq('رفع كبير بيتقسم ويرجع زي ما هو', (await fetch(S, {method: 'PUT', headers: phone(), body: big})).status, 200);
    eq('… نفس البايتات', Buffer.from(await (await fetch(S, {headers: viewer()})).arrayBuffer()).equals(big), true);
    await fetch(S, {method: 'PUT', headers: phone(), body: snap(L.key, 8713.7)});
    // تخمين الباسورد: 10 محاولات وبعدين يستنى ساعة
    const L2 = link('another1'); await fetch(U + '/api/s/' + L2.id, {method: 'PUT', headers: {authorization: 'Bearer ' + L2.tok, 'x-sub': L2.proof}, body: snap(L2.key, 1)});
    for (let i = 0; i < 10; i++) await fetch(U + '/api/s/' + L2.id, {headers: viewer('guess' + i + 'xxxxxxxxxxxxxxxxxxxxxxxx')});
    eq('بعد 10 غلط بيقفل', (await fetch(U + '/api/s/' + L2.id, {headers: viewer(L2.proof)})).status, 429);
    eq('واللينك التاني مش متأثر', (await fetch(S, {headers: viewer()})).status, 200);

    console.log('التحويل من الآيفون');
    const C = S + '/cmd';
    const cmd1 = {k: 'xfer', id: 'abcdef123456', t: Date.now(), to: '01012345678', a: '500', pin: '123456', w: 'vfs3'};
    eq('طلب من غير باسورد مرفوض', (await fetch(C, {method: 'POST', body: sealCmd(L.key, cmd1)})).status, 403);
    eq('طلب بشكل غلط مرفوض', (await fetch(C, {method: 'POST', headers: viewer(), body: seal(L.key, 2, Buffer.from('[]'))})).status, 400);
    eq('الخط بتوكن غلط مرفوض', await wsOpen(PORT, '/api/s/' + L.id + '/ws', b64(crypto.randomBytes(24))).then(() => 'opened', e => e.message), 'status 403');
    eq('الخط من غير WebSocket مرفوض', (await fetch(S + '/ws', {headers: phone()})).status, 426);
    const ws = await wsOpen(PORT, '/api/s/' + L.id + '/ws', L.tok);
    ws.send('ping'); eq('السيرفر بيرد على البينج', await ws.next(), 'pong');
    const pr2 = await (await fetch(C, {method: 'POST', headers: viewer(), body: sealCmd(L.key, cmd1)})).json();
    eq('الطلب اتقبل والأندرويد متصل', pr2.live, true);
    eq('الأندرويد سمع "cmd" في نفس اللحظة', await ws.next().catch(e => e.message), 'cmd');
    eq('الآيفون ميقدرش يقرا الطلبات', (await fetch(C, {headers: viewer()})).status, 401);
    eq('موبايل تاني ميقدرش يقرا الطلبات', (await fetch(C, {headers: phone(b64(crypto.randomBytes(24)))})).status, 403);
    const lst = await (await fetch(C, {headers: phone()})).json();
    eq('الأندرويد بيجيب الطلب', lst.cmds.length, 1);
    const raw1 = Buffer.from(lst.cmds[0].b, 'base64url'), got1 = openCmd(L.key, raw1);
    eq('… ويفتحه بالمفتاح', got1.to + '/' + got1.a + '/' + got1.pin, '01012345678/500/123456');
    eq('السيرفر شايف بايتات مقفولة بس', raw1.includes(Buffer.from('01012345678')) || raw1.includes(Buffer.from('123456')), false);
    eq('الأندرويد بيمسحه بعد ما يشوفه', (await fetch(C + '?upto=' + lst.cmds[0].n, {method: 'DELETE', headers: phone()})).status, 200);
    eq('… ومفيش حاجة تاني', (await (await fetch(C, {headers: phone()})).json()).cmds.length, 0);
    eq('صفحة الآيفون بتعرف إن الأندرويد متصل', (await fetch(S, {headers: viewer()})).headers.get('x-live'), '1');
    ws.close(); await new Promise(r => setTimeout(r, 500));
    eq('… ولما يقفل بتعرف', (await fetch(S, {headers: viewer()})).headers.get('x-live'), '0');
    eq('طلب والأندرويد مش متصل بيستنى', (await (await fetch(C, {method: 'POST', headers: viewer(), body: sealCmd(L.key, {...cmd1, id: 'second123456'})})).json()).live, false);
    eq('… ويلاقيه أول ما يتصل', (await (await fetch(C, {headers: phone()})).json()).cmds.length, 1);
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});

    console.log('الإشعارات');
    const ua = crypto.createECDH('prime256v1'); ua.generateKeys(); const auth = crypto.randomBytes(16);
    const subj = {endpoint: PS + '/push/one', keys: {p256dh: b64(ua.getPublicKey()), auth: b64(auth)}};
    eq('الاشتراك من غير باسورد مرفوض', (await fetch(S + '/sub', {method: 'POST', headers: {'content-type': 'application/json'}, body: JSON.stringify(subj)})).status, 403);
    eq('سيرفر push غريب مرفوض', (await fetch(S + '/sub', {method: 'POST', headers: {...viewer(), 'content-type': 'application/json'}, body: JSON.stringify({...subj, endpoint: 'https://evil.example.com/x'})})).status, 400);
    eq('الآيفون بيشترك', (await fetch(S + '/sub', {method: 'POST', headers: {...viewer(), 'content-type': 'application/json'}, body: JSON.stringify(subj)})).status, 200);
    eq('مفتاح الإشعارات ظاهر للصفحة', (await (await fetch(U + '/api/key')).json()).key, VPUB);
    const msgs = [{title: '+7,000 ج من تجربة', body: 'فودافون كاش · الرصيد 8,713.70', tag: 'a1'}];
    eq('حد غريب ميقدرش يبعت إشعار', (await fetch(S + '/push', {method: 'POST', headers: phone(b64(crypto.randomBytes(24))), body: seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))})).status, 403);
    const pr = await (await fetch(S + '/push', {method: 'POST', headers: phone(), body: seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))})).json();
    eq('الموبايل بيبعت إشعار', pr.sent, 1);
    const one = got[got.length - 1];
    eq('بيوصل لخدمة الـ push', one && one.path, '/push/one');
    eq('مقفول بطريقة aes128gcm', one.h['content-encoding'], 'aes128gcm');
    const inner = ece.decrypt(one.body, {version: 'aes128gcm', privateKey: ua, authSecret: b64(auth)});
    eq('خدمة الـ push مش شايفة نص الإشعار', one.body.includes(Buffer.from('7,000')) || inner.includes(Buffer.from('7,000')), false);
    eq('الآيفون بيفتحه بالمفتاح', JSON.parse(unseal(L.key, inner))[0].title, '+7,000 ج من تجربة');
    const m = /^vapid t=([^.]+)\.([^.]+)\.([^,]+), k=(.+)$/.exec(one.h.authorization || '');
    const claims = m && JSON.parse(Buffer.from(m[2], 'base64url'));
    eq('توقيع VAPID سليم', !!m && crypto.verify('sha256', Buffer.from(m[1] + '.' + m[2]), {key: crypto.createPublicKey({key: {kty: 'EC', crv: 'P-256', x: vk.x, y: vk.y}, format: 'jwk'}), dsaEncoding: 'ieee-p1363'}, Buffer.from(m[3], 'base64url')), true);
    eq('… لنفس الخدمة', claims && claims.aud, PS);
    status = 410;
    await fetch(S + '/push', {method: 'POST', headers: phone(), body: seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))});
    status = 201;
    eq('اشتراك ميت بيتشال لوحده', (await (await fetch(S + '/push', {method: 'POST', headers: phone(), body: seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))})).json()).sent, 0);
    await fetch(S + '/sub', {method: 'POST', headers: {...viewer(), 'content-type': 'application/json'}, body: JSON.stringify(subj)});

    console.log('صوت الكاشير على الآيفون (Bark)');
    // نفس Sync.kt و view.html: مفتاح Bark من مفتاح اللينك، وكل إشعار مقفول AES-256-GCM زي ما Bark بيفتحه
    const BA = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789';
    const bkey = (() => { const d = crypto.createHmac('sha256', L.key).update('flashon-bark-v1').digest(); let k = ''; for (let i = 0; i < 32; i++) k += BA[d[i] % BA.length]; return k; })();
    const bseal = o => { const r = crypto.randomBytes(12); let iv = ''; for (let i = 0; i < 12; i++) iv += BA[r[i] % BA.length];
      const c = crypto.createCipheriv('aes-256-gcm', Buffer.from(bkey), Buffer.from(iv)); return {c: Buffer.concat([c.update(JSON.stringify(o)), c.final(), c.getAuthTag()]).toString('base64'), i: iv}; };
    const bopen = x => { const b = Buffer.from(x.ciphertext, 'base64'), d = crypto.createDecipheriv('aes-256-gcm', Buffer.from(bkey), Buffer.from(x.iv));
      d.setAuthTag(b.subarray(b.length - 16)); return JSON.parse(Buffer.concat([d.update(b.subarray(0, b.length - 16)), d.final()])); };
    const DEV = 'AbCdEfGhIjKlMnOpQrStUv';
    const barkOn = (dev, h = viewer()) => fetch(S + '/bark', {method: 'POST', headers: {...h, 'content-type': 'application/json'}, body: JSON.stringify({device: dev, test: bseal({title: 'محافظي', body: 'تجربة', sound: 'paymentsuccess'})})});
    const xb = async () => (await fetch(S, {headers: viewer()})).headers.get('x-bark');
    eq('مقفول في الأول', await xb(), '0');
    eq('تشغيله من غير باسورد مرفوض', (await barkOn(DEV, {})).status, 403);
    eq('لينك Bark غلط مرفوض', (await barkOn('bad key!')).status, 400);
    bstatus = 400;
    eq('لو Bark مش عارف الجهاز مبيتشغلش', (await (await barkOn(DEV)).json()).ok, false);
    eq('… ويفضل مقفول', await xb(), '0');
    bstatus = 200;
    eq('إشعار التجربة وصل Bark', (await (await barkOn(DEV)).json()).ok, true);
    const bt = got[got.length - 1], btj = JSON.parse(bt.body);
    eq('… على سيرفر Bark لنفس الجهاز', [bt.path, btj.device_key], ['/bark/push', DEV]);
    eq('… وBark مش شايف غير بايتات مقفولة وجملة ثابتة', Object.keys(btj).sort().join(','), 'body,ciphertext,device_key,iv,title');
    eq('… والجملة الثابتة مفيهاش حاجة من الإشعار (بتظهر بدل «Empty Message» لو الآيفون مفتحش القفل)', [btj.title, /إشعار جديد/.test(btj.body), /[0-9]|تجربة/.test(btj.body)], ['محافظي', true, false]);
    eq('… والآيفون بيفتحه بمفتاح Bark', bopen(btj).body, 'تجربة');
    eq('الصفحة بتعرف إنه شغال', await xb(), '1');
    const push2 = items => fetch(S + '/push', {method: 'POST', headers: {...phone(), 'content-type': 'application/json'}, body: JSON.stringify({w: b64(seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))), b: items})});
    let n0 = got.length;
    const r3 = await (await push2([bseal({title: '+7,000 ج من تجربة', body: 'فودافون كاش · الرصيد 8,713.70', sound: 'paymentsuccess', group: 'محافظي', level: 'timeSensitive'})])).json();
    const s3 = got.slice(n0);
    eq('إشعار الفلوس راح Bark', r3.bark, true);
    eq('… مرة واحدة من غير الإشعار العادي (علشان ميتكررش)', s3.map(x => x.path), ['/bark/push']);
    eq('… ونفس الجملة الثابتة مع كل إشعار', [JSON.parse(s3[0].body.toString()).title, JSON.parse(s3[0].body.toString()).body], [btj.title, btj.body]);
    eq('… وBark مش شايف المبلغ', s3[0].body.includes(Buffer.from('7,000')), false);
    eq('… والآيفون بيفتحه وفيه صوت الكاشير', bopen(JSON.parse(s3[0].body)).sound, 'paymentsuccess');
    eq('إشعار Bark بشكل غلط بيتشال', (await (await push2([{c: 'not base64!', i: 'short'}])).json()).bark, false);
    // رد على طلب من الآيفون (p: 1): إشعار الصفحة الأول بتفاصيله، وBark لو موصلش
    const push3 = () => fetch(S + '/push', {method: 'POST', headers: {...phone(), 'content-type': 'application/json'}, body: JSON.stringify({w: b64(seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))), b: [bseal({title: 'x', body: 'y'})], p: 1})});
    n0 = got.length;
    const rp = await (await push3()).json();
    eq('رد التحويل من الآيفون: إشعار الصفحة بس، مرة واحدة', [rp.sent, rp.bark, got.slice(n0).filter(x => x.path === '/bark/push').length, got.length - n0], [1, false, 0, 1]);
    status = 500; n0 = got.length;
    const rq = await (await push3()).json();
    eq('… ولو إشعار الصفحة موصلش بيروح Bark', [rq.sent, rq.bark, got.slice(n0).filter(x => x.path === '/bark/push').length], [0, true, 1]);
    status = 201;
    bstatus = 500;
    n0 = got.length;
    const r4 = await (await push2([bseal({title: 'x', body: 'y'})])).json();
    eq('لو Bark وقع بيبعت الإشعار العادي', [r4.bark, r4.sent], [false, 1]);
    bstatus = 200;
    eq('التطبيق القديم (البايتات لوحدها) لسه شغال', (await (await fetch(S + '/push', {method: 'POST', headers: phone(), body: seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))})).json()).sent, 1);
    eq('شكل جديد من غير الإشعار العادي مرفوض', (await fetch(S + '/push', {method: 'POST', headers: {...phone(), 'content-type': 'application/json'}, body: '{"b":[]}'})).status, 400);
    eq('قفله من غير باسورد مرفوض', (await fetch(S + '/bark', {method: 'DELETE'})).status, 403);
    eq('قفله', (await fetch(S + '/bark', {method: 'DELETE', headers: viewer()})).status, 200);
    eq('… ورجع الإشعار العادي', [await xb(), (await (await push2([bseal({title: 'x'})])).json()).sent], ['0', 1]);

    console.log('Bark بطيء');
    eq('Bark اشتغل تاني', (await (await barkOn(DEV)).json()).ok, true);
    bdelay = 6000; n0 = got.length;
    const t5 = Date.now(), r5 = await (await push2([bseal({title: 'x', body: 'y'})])).json(), ms5 = Date.now() - t5;
    eq('Bark مردّش في 3 ثواني: الإشعار العادي راح', [r5.bark, r5.sent], [false, 1]);
    eq('… ومستناش Bark أكتر من 3 ثواني ونص', ms5 < 4500, true);
    bdelay = 0;
    await fetch(S + '/bark', {method: 'DELETE', headers: viewer()});

    console.log('حالة الأندرويد');
    // نفس Sync.kt: الحالة مقفولة نسخة 4 ومربوطة بالاستخدام ده، وإشعار «الأندرويد مش على النت» مقفول جاهز
    const SAAD = Buffer.from('flashon-stat-v1');
    const sealStat = o => { const iv = crypto.randomBytes(12), c = crypto.createCipheriv('aes-256-gcm', L.key, iv); c.setAAD(SAAD); return Buffer.concat([Buffer.from([4]), iv, c.update(JSON.stringify(o)), c.final(), c.getAuthTag()]); };
    const openStat = b => { const d = crypto.createDecipheriv('aes-256-gcm', L.key, b.subarray(1, 13)); d.setAAD(SAAD); d.setAuthTag(b.subarray(b.length - 16)); return JSON.parse(Buffer.concat([d.update(b.subarray(13, b.length - 16)), d.final()])); };
    const offMsg = [{title: '⚠️ الأندرويد مش على النت', body: 'آخر مرة 7:43 · البطارية 45%', tag: 'al-net'}];
    const stat = (o, withOff = true, h = phone()) => fetch(S + '/stat', {method: 'POST', headers: {...h, 'content-type': 'application/json'},
      body: JSON.stringify({s: b64(sealStat(o)), ...(withOff ? {w: b64(seal(L.key, 2, Buffer.from(JSON.stringify(offMsg)))), b: [bseal({title: 'x'})]} : {})})});
    eq('الحالة من غير مفتاح الموبايل مرفوضة', (await fetch(S + '/stat', {method: 'POST', body: '{}'})).status, 401);
    eq('… ومن موبايل تاني', (await stat({bat: 1}, true, phone(b64(crypto.randomBytes(24))))).status, 403);
    eq('حالة بشكل غلط مرفوضة', (await fetch(S + '/stat', {method: 'POST', headers: {...phone(), 'content-type': 'application/json'}, body: '{"s":"not base64!"}'})).status, 400);
    const st1 = await (await stat({t: Date.now(), bat: 45, chg: 'ac', net: 'wifi', sims: [{slot: 1, name: 'Vodafone', st: 0, lvl: 3}]})).json();
    eq('الموبايل بيبعت حالته', [st1.ok, st1.back, st1.cmds], [true, 0, 0]);
    const gs = await fetch(S, {headers: viewer()});
    eq('الآيفون بيفتح الحالة بالمفتاح', openStat(Buffer.from(gs.headers.get('x-stat'), 'base64url')).bat, 45);
    eq('… والسيرفر مش شايف غير بايتات مقفولة', gs.headers.get('x-stat').includes('wifi'), false);
    eq('… وآخر مرة سمع منه دلوقتي', Math.abs(Date.now() - +gs.headers.get('x-seen')) < 5000, true);
    eq('… حتى في رد «مفيش جديد»', (await fetch(S + '?since=' + encodeURIComponent(gs.headers.get('x-at')), {headers: viewer()})).headers.get('x-stat'), gs.headers.get('x-stat'));
    // الأندرويد سكت (هنا 2.5 ثانية بدل ربع ساعة): السيرفر بيبعت الإشعار اللي اتقفل جاهز
    n0 = got.length;
    await new Promise(r => setTimeout(r, 5000));
    const offs = got.slice(n0).filter(x => x.path === '/push/one');
    eq('الأندرويد سكت: إشعار «مش على النت» راح الآيفون مرة واحدة', offs.length, 1);
    eq('… والآيفون بيفتحه', offs[0] && JSON.parse(unseal(L.key, ece.decrypt(offs[0].body, {version: 'aes128gcm', privateKey: ua, authSecret: b64(auth)})))[0].title, offMsg[0].title);
    const st2 = await (await stat({t: Date.now(), bat: 44})).json();
    eq('الأندرويد رجع: السيرفر بيقوله إن الآيفون اتبلغ', st2.back > 0, true);
    eq('… مرة واحدة بس', (await (await stat({t: Date.now(), bat: 44})).json()).back, 0);
    await fetch(S + '/cmd', {method: 'POST', headers: {...viewer(), 'content-type': 'application/octet-stream'}, body: sealCmd(L.key, {k: 'set', id: 'set1', t: Date.now()})});
    eq('طلب من الآيفون مستني: الموبايل بيعرف من الحالة', (await (await stat({t: Date.now(), bat: 44}, false)).json()).cmds, 1);
    await fetch(S + '/cmd?upto=999', {method: 'DELETE', headers: phone()});
    n0 = got.length;
    await new Promise(r => setTimeout(r, 4000));
    eq('من غير إشعار جاهز (التنبيه مقفول): مفيش إشعار لما يسكت', got.slice(n0).filter(x => x.path === '/push/one').length, 0);

    console.log('الصفحة');
    const page = await (await fetch(U + '/')).text();
    eq('الصفحة فيها وضع الاطلاع', page.includes('window.WalletView'), true);
    eq('وأيقونة للآيفون', page.includes('apple-touch-icon'), true);
    eq('الأيقونة موجودة', (await fetch(U + '/icon.png')).headers.get('content-type'), 'image/png');
    eq('ملف الإشعارات موجود', (await fetch(U + '/sw.js')).headers.get('content-type'), 'text/javascript; charset=utf-8');
    eq('الخطوط بتتحمل', (await fetch(U + '/fonts/IBMPlexSansArabic-Bold.ttf')).status, 200);

    const {chromium, devices} = require('playwright');
    const br = await chromium.launch();
    const ctx = await br.newContext({...devices['iPhone 13']});
    const pg = await ctx.newPage(); const errs = []; pg.on('pageerror', e => errs.push(String(e)));
    const fonts = []; pg.on('response', r => { if (r.url().includes('/fonts/')) fonts.push(r.status()); });
    await pg.goto(U + '/#' + L.id + '.' + L.salt);   // اللينك القديم بـ # بيتحول لوحده
    await pg.waitForSelector('#vpwi');
    eq('اللينك بقى في العنوان نفسه', new URL(pg.url()).pathname, '/v/' + L.id + '.' + L.salt);
    const mhref = await pg.getAttribute('link[rel=manifest]', 'href');
    eq('ملف الأيقونة خاص باللينك ده', mhref, '/m/' + L.id + '.' + L.salt + '.webmanifest');
    eq('أيقونة الشاشة الرئيسية بتفتح نفس اللينك', (await (await fetch(U + mhref)).json()).start_url, '/v/' + L.id + '.' + L.salt);
    await pg.waitForTimeout(300);
    eq('الخطوط بتتحمل جوه /v/', fonts.length > 0 && fonts.every(x => x === 200), true);
    eq('بيطلب الباسورد الأول', (await pg.innerText('body')).includes('8,713.70'), false);
    await pg.fill('#vpwi', 'wrongpass'); await pg.click('#vpwb');
    await pg.waitForFunction(() => document.getElementById('vpwm') && document.getElementById('vpwm').textContent, null, {timeout: 15000});
    eq('باسورد غلط بيقول غلط', await pg.innerText('#vpwm'), 'الباسورد غلط');
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-pw.png'});
    await pg.fill('#vpwi', 'secret123'); await pg.click('#vpwb');
    await pg.waitForFunction(() => document.body.innerText.includes('8,713.70'), null, {timeout: 15000}).catch(() => {});
    const txt = await pg.innerText('body');
    eq('الرصيد ظاهر على الآيفون', txt.includes('8,713.70'), true);
    eq('مفيش شريط تحت لما كله تمام', /آخر تحديث من الموبايل/.test(txt), false);
    eq('مفيش تنبيه بطارية الأندرويد على الآيفون', await pg.locator('.minibat:not(.bark)').count(), 0);
    eq('فيه زرار صوت الكاشير (Bark)', await pg.locator('.minibat.bark [data-act=bark]').count(), 1);
    const tab = async (p, t) => { await p.click('#nav [data-act=tab][data-t=' + t + ']'); await p.waitForTimeout(250); };
    eq('الشريط اللي تحت على الآيفون: الرئيسية والعمليات والرسايل والأندرويد (من غير إعدادات)', (await pg.locator('#nav [data-act=tab]').evaluateAll(x => x.map(e => e.dataset.t))).join(','), 'home,txs,sms,dev');
    eq('مفيش تنبيه وكل حاجة شغالة', await pg.locator('#app .alert').count(), 0);
    eq('الباسورد نفسه مش محفوظ', await pg.evaluate(() => JSON.stringify(localStorage).includes('secret123')), false);
    // زي أيقونة الآيفون: بتفتح /v/… في مكان تخزين لوحده، فبيطلب الباسورد مرة واحدة ويفتح
    const p3 = await (await br.newContext({...devices['iPhone 13']})).newPage();
    await p3.goto(U + '/v/' + L.id + '.' + L.salt); await p3.waitForSelector('#vpwi');
    await p3.fill('#vpwi', 'secret123'); await p3.click('#vpwb');
    await p3.waitForFunction(() => document.body.innerText.includes('8,713.70'), null, {timeout: 15000}).catch(() => {});
    eq('من الأيقونة بيفتح بالباسورد', (await p3.innerText('body')).includes('8,713.70'), true);
    await pg.reload(); await pg.waitForFunction(() => document.body.innerText.includes('8,713.70'), null, {timeout: 15000}).catch(() => {});
    eq('المرة التانية بيفتح من غير باسورد', (await pg.innerText('body')).includes('8,713.70'), true);
    await pg.click('[data-act=tx]'); await pg.waitForTimeout(400);
    eq('نص الرسالة بيظهر', (await pg.innerText('#sheet')).includes('رسالة تجربة'), true);
    eq('مفيش أزرار تصحيح', await pg.locator('#sheet [data-act=settype]').count(), 0);
    await pg.evaluate(() => document.getElementById('sheetBg').click());
    // صوت الكاشير: الصفحة بتعمل نفس مفتاح Bark اللي الأندرويد بيقفل بيه، وبتبعت إشعار تجربة
    await pg.waitForTimeout(300);
    await pg.click('.minibat.bark [data-act=bark]'); await pg.waitForSelector('#bkkey');
    eq('مفتاح Bark على الآيفون هو نفس اللي الأندرويد بيقفل بيه', (await pg.innerText('#bkkey')).trim(), bkey);
    await pg.fill('#bkurl', 'https://api.day.app/' + DEV + '/هنا');
    n0 = got.length;
    await pg.click('[data-bk=test]');
    await pg.waitForFunction(() => /اتبعت/.test(document.getElementById('bkmsg').textContent), null, {timeout: 10000}).catch(() => {});
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-barksheet.png'});
    const pt = got.slice(n0).find(x => x.path === '/bark/push');
    eq('إشعار التجربة من الآيفون بيتفتح بنفس المفتاح وفيه صوت الكاشير', pt && bopen(JSON.parse(pt.body)).sound, 'paymentsuccess');
    eq('… وBark اتشغل', await xb(), '1');
    await pg.evaluate(() => document.getElementById('sheetBg').click()); await pg.waitForTimeout(300);
    eq('سطر صوت الكاشير راح من الرئيسية', await pg.locator('.minibat.bark').count(), 0);
    await tab(pg, 'dev');
    eq('زرار «صوت الكاشير شغال» ظاهر في صفحة الأندرويد', await pg.locator('.pill[data-act=bark]').count(), 1);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-bark.png'});
    await tab(pg, 'home');
    await fetch(S + '/bark', {method: 'DELETE', headers: viewer()});
    // ملف الإشعارات بيفتح الإشعار بالمفتاح المحفوظ على الآيفون
    let sw = ctx.serviceWorkers()[0]; for (let i = 0; !sw && i < 20; i++) { await pg.waitForTimeout(250); sw = ctx.serviceWorkers()[0]; }
    const sealedPush = [...seal(L.key, 2, Buffer.from(JSON.stringify(msgs)))];
    const opened = sw && await sw.evaluate(a => unlock(new Uint8Array(a).buffer).then(x => x[0].title), sealedPush);
    eq('الإشعار بيتفتح على الآيفون', opened, '+7,000 ج من تجربة');
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-view.png'});
    // التحويل من الآيفون: الصفحة بتقفل الطلب بالمفتاح وتبعته، والأندرويد بيسمع ويفتحه
    const ws2 = await wsOpen(PORT, '/api/s/' + L.id + '/ws', L.tok);
    await pg.evaluate(() => App.reload()); await pg.waitForTimeout(800);
    eq('زرار التحويل ظاهر على الآيفون', await pg.isVisible('[data-act=xfer]'), true);
    await pg.click('[data-act=xfer]'); await pg.waitForTimeout(400);
    eq('بيقول إن الأندرويد متصل', (await pg.innerText('#sheet')).includes('الأندرويد متصل دلوقتي'), true);
    eq('بيختار الخط اللي هيحوّل منه', await pg.locator('#sheet [data-act=xacc]').count(), 2);
    // our own keypad types everything: no box that brings up the iPhone keyboard
    const keys = async s => { for (const d of s) await pg.click('#sheet .xpad [data-act=xk][data-d="' + d + '"]'); };
    eq('مفيش خانة بتفتح كيبورد الآيفون', await pg.locator('#sheet input, #sheet textarea').count(), 0);
    await keys('01012345678');
    eq('الرقم لما يكمل بيروح على المبلغ لوحده', await pg.evaluate(() => document.getElementById('xf_ab').classList.contains('on')), true);
    await keys('750');
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-xfer1.png'});
    await pg.click('#sheet [data-act=xacc][data-w=vfs5]'); await pg.waitForTimeout(200);
    eq('… ومبيمسحش اللي اتكتب', await pg.innerText('#xf_tov') + '/' + await pg.innerText('#xf_av'), '01012345678/750');
    await pg.click('[data-act=xnext]'); await pg.waitForTimeout(300);
    eq('بيأكد الرقم والمبلغ والخط قبل الرقم السري', /750[\s\S]*01012345678[\s\S]*خط 2/.test(await pg.innerText('#sheet')), true);
    await pg.click('[data-act=xgo]'); await pg.waitForTimeout(200);
    eq('من غير الرقم السري مبيبعتش', await pg.isVisible('#xgo'), true);
    await keys('654321');
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-xfer.png'});
    await pg.click('[data-act=xgo]');
    eq('الأندرويد سمع الطلب', await ws2.next().catch(e => e.message), 'cmd');
    const l2 = await (await fetch(C, {headers: phone()})).json();
    const c2 = l2.cmds.length && openCmd(L.key, Buffer.from(l2.cmds[l2.cmds.length - 1].b, 'base64url'));
    eq('الطلب اتفتح على الأندرويد صح', c2 && [c2.k, c2.to, c2.a, c2.pin, c2.w].join('/'), 'xfer/01012345678/750/654321/vfs5');
    eq('… وجديد', c2 && Math.abs(Date.now() - c2.t) < 60000, true);
    await pg.waitForFunction(() => document.body.innerText.includes('اتبعت للأندرويد'), null, {timeout: 5000}).catch(() => {});
    eq('الآيفون بيعرض إنه اتبعت', (await pg.innerText('body')).includes('اتبعت للأندرويد'), true);
    eq('مفيش خانة باسورد للرقم السري (مفيش شباك Face ID)', await pg.locator('#sheet input[type=password]').count(), 0);
    eq('الرقم السري مش محفوظ على الآيفون', await pg.evaluate(() => JSON.stringify(localStorage).includes('654321')), false);
    // الأندرويد خلّص ورفع النتيجة
    const done = sample(8713.7); done.data.xfer.list = [{id: c2.id, to: '01012345678', a: 750, from: 'iphone', w: 'vfs5', st: 'ok', msg: 'تم تحويل 750 جنيه بنجاح', at: Date.now(), up: Date.now(), sms: 'a2', ref: '0288885599000'}];
    done.data.txs.unshift({id: 'a2', w: 'vf', p: 'vf', type: 'out', kind: 'تحويل', amount: 750, fee: 1, balance: 7962.7, phone: '01012345678', name: '01012345678', smsName: null, time: Date.now(), how: 'words', ref: '0288885599000'});
    done.data.bodies.a2 = 'تم تحويل 750 جنيه لرقم 01012345678 مصاريف الخدمة 1 جنيه رصيد حسابك فى فودافون كاش الحالي 7962.70 رقم العملية: 0288885599000';
    await fetch(S, {method: 'PUT', headers: phone(), body: seal(L.key, 1, zlib.gzipSync(Buffer.from(JSON.stringify(done))))});
    await pg.evaluate(() => App.reload());
    await pg.waitForFunction(() => document.body.innerText.includes('اتحوّل'), null, {timeout: 8000}).catch(() => {});
    eq('الآيفون بيعرض إن التحويل تم', (await pg.innerText('body')).includes('اتحوّل'), true);
    // «الأندرويد» على الآيفون: الحالة اللي الأندرويد قفلها، مفتوحة هنا بالمفتاح. سطر صغير في الرئيسية، وكل التفاصيل في صفحته
    await stat({t: Date.now(), bat: 15, chg: '', net: 'data', sims: [{slot: 1, name: 'Vodafone', st: 0, lvl: 3}, {slot: 2, name: 'Etisalat', st: 1, lvl: -1}]}, false);
    await pg.evaluate(() => App.reload());
    await pg.waitForFunction(() => /15%/.test((document.querySelector('.devline') || {}).textContent || ''), null, {timeout: 8000}).catch(() => {});
    eq('حالة الأندرويد ظاهرة في الرئيسية نفسها (البطارية، والخط الواقع بالأحمر)', /15%[\s\S]*خط 2/.test(await pg.innerText('.devline').catch(() => '')) && await pg.locator('.devline .w').count() === 2, true);
    await pg.click('.devline'); await pg.waitForTimeout(250);
    const dv = await pg.innerText('.dev').catch(() => '');
    eq('كارت الأندرويد على الآيفون: البطارية والشاحن', /15%[\s\S]*مش على الشاحن/.test(dv), true);
    eq('… والنت والخطوط (خط من غير شبكة باين)', dv.includes('داتا الموبايل') && dv.includes('خط 1 · Vodafone') && dv.includes('خط 2 · Etisalat · مفيش شبكة'), true);
    eq('… والبطارية القليلة والخط الواقع باللون الأحمر', await pg.locator('.dev .facts .warn').count(), 2);
    eq('… ومتصل دلوقتي', dv.includes('متصل'), true);
    await pg.locator('.dev').screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-dev.png'}).catch(() => {});
    // «إشعارات الآيفون»: التغيير بيتقفل ويروح للأندرويد، والسيرفر مش شايف إيه اللي اتغير
    await pg.click('.dev [data-act=relay]'); await pg.waitForTimeout(300);
    const rs = await pg.innerText('body');
    eq('شاشة إشعارات الآيفون بتفتح', rs.includes('إشعارات الآيفون') && rs.includes('الأكواد') && rs.includes('WhatsApp'), true);
    eq('… وفيها كل الاختيارات', await pg.locator('[data-rl]').count() + '/' + await pg.locator('[data-rlapp]').count(), '8/1');
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});
    await pg.click('label:has([data-rlapp="com.whatsapp"])'); await pg.waitForTimeout(800);
    let rl = await (await fetch(C, {headers: phone()})).json();
    let rc1 = rl.cmds.length && openCmd(L.key, Buffer.from(rl.cmds[rl.cmds.length - 1].b, 'base64url'));
    eq('اختيار واتساب راح للأندرويد مقفول', rc1 && rc1.k + '/' + JSON.stringify(rc1.relay), 'set/{"apps":["com.whatsapp"]}');
    eq('… والسيرفر مش شايفه', JSON.stringify(rl).includes('whatsapp'), false);
    await pg.click('label:has([data-rl=svc])'); await pg.waitForTimeout(800);
    rl = await (await fetch(C, {headers: phone()})).json();
    rc1 = rl.cmds.length && openCmd(L.key, Buffer.from(rl.cmds[rl.cmds.length - 1].b, 'base64url'));
    eq('تشغيل «الخدمات والعروض» راح للأندرويد', rc1 && JSON.stringify(rc1.relay), '{"svc":true}');
    await pg.evaluate(() => App.reload()); await pg.waitForTimeout(600);
    eq('الاختيار فاضل متعلّم لحد ما الأندرويد ياخده', await pg.isChecked('[data-rl=svc]') && await pg.isChecked('[data-rlapp="com.whatsapp"]'), true);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-relay.png'});
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});
    await pg.click('[data-act=back]'); await pg.waitForTimeout(300);
    eq('الرجوع من إشعارات الآيفون بيرجع لصفحة الأندرويد', await pg.locator('.dev').count(), 1);
    await tab(pg, 'home');
    // الإيصال: من رسالة فودافون نفسها، والرصيد مستخبي
    eq('بيقول إن رسالة فودافون أكدته', (await pg.innerText('body')).includes('اتأكد برسالة فودافون'), true);
    await pg.click('[data-act=receipt]'); await pg.waitForTimeout(500);
    // the receipt shows as its picture; Vodafone's SMS text is under it (folded)
    const rc = await pg.evaluate(() => document.getElementById('sheet').textContent);
    eq('الإيصال فيه المبلغ ورقم العملية', rc.includes('750') && rc.includes('0288885599000'), true);
    eq('… والرصيد مستخبي', rc.includes('7962') || rc.includes('7,962'), false);
    await pg.waitForFunction(() => { const b = document.getElementById('rcshare'); return b && !b.disabled; }, null, {timeout: 8000}).catch(() => {});
    eq('صورة الإيصال جاهزة', await pg.evaluate(() => !document.getElementById('rcshare').disabled), true);
    eq('الإيصال معروض صورة في الشاشة', await pg.evaluate(() => { const i = document.querySelector('#rcimg img'); return !!i && i.src.startsWith('data:image/png;base64,') && i.src.length > 20000; }), true);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-receipt.png'});
    await pg.click('#rcshare'); await pg.waitForTimeout(500);
    const src = await pg.getAttribute('#sheet img', 'src').catch(() => null);
    eq('من غير زرار مشاركة: الصورة نفسها تتحفظ بالضغط عليها', !!src && src.startsWith('data:image/png;base64,') && src.length > 20000, true);
    await pg.evaluate(() => document.getElementById('sheetBg').click());
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});
    ws2.close(); await new Promise(r => setTimeout(r, 500));
    // الأندرويد مش على الخط (شاشته مطفية): بعد الطلب الآيفون بيعرض رسالة الصحيان جاهزة
    await pg.evaluate(() => App.reload()); await pg.waitForTimeout(800);
    await pg.click('[data-act=xfer]'); await pg.waitForTimeout(300);
    // the iPhone's contacts: where Safari has no Contact Picker, a phone box comes up for the iPhone's own «Contacts»
    eq('زرار جهات الاتصال ظاهر', await pg.locator('#sheet [data-act=xbook]').count(), 1);
    await pg.click('#sheet [data-act=xbook]'); await pg.waitForTimeout(150);
    eq('من غير Contact Picker بتظهر خانة رقم بجهات الاتصال', await pg.getAttribute('#xf_bookin', 'autocomplete'), 'tel');
    await pg.fill('#xf_bookin', '+20 101 234 5678'); await pg.waitForTimeout(150);
    eq('… والرقم اللي اختاره بيتكتب ويروح على المبلغ', [await pg.innerText('#xf_tov'), await pg.evaluate(() => document.getElementById('xf_ab').classList.contains('on')), await pg.locator('#xf_book').count()].join('/'), '01012345678/true/0');
    // Safari's list is switched off there: the steps to switch it on, and back with nothing lost
    await pg.click('#sheet [data-act=xfield][data-f=to]'); await pg.waitForTimeout(100);
    eq('مفيش أرقام ثابتة تحت «لمين؟»', [await pg.locator('#sheet [data-act=xto]').count(), await pg.locator('#xf_chips .num').count()], [0, 0]);
    await pg.click('#sheet [data-act=xhow]'); await pg.waitForTimeout(150);
    eq('القايمة مقفولة من الآيفون: خطوات تشغيلها', /Contact Picker API/.test(await pg.innerText('#sheet')), true);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-how.png'});
    await pg.click('#sheet [data-act=xhowback]'); await pg.waitForTimeout(150);
    eq('… والرجوع للتحويل بنفس الرقم', await pg.innerText('#xf_tov'), '01012345678');
    // with the Contact Picker (Safari's flag on): one tap, the number and the name come back
    await pg.evaluate(() => Object.defineProperty(navigator, 'contacts', {configurable: true, value: {select: () => Promise.resolve([{name: ['مصطفى'], tel: ['+20 100 517 4644']}])}}));
    await pg.click('#sheet [data-act=xfield][data-f=to]'); await pg.click('#sheet [data-act=xbook]'); await pg.waitForTimeout(200);
    eq('من Contact Picker: الرقم والاسم', await pg.innerText('#xf_tov') + '/' + await pg.innerText('#xf_ton'), '01005174644/مصطفى');
    // a contact with several numbers: picked as "several" (iOS marks it instead of opening its card, where a tap calls),
    // and its numbers show here to pick one
    await pg.evaluate(() => Object.defineProperty(navigator, 'contacts', {configurable: true, value: {select: (p, o) => Promise.resolve(o && o.multiple ? [{name: ['أحمد'], tel: ['01011112222', '+20 155 109 9080', '0223456789']}] : [])}}));
    await pg.click('#sheet [data-act=xfield][data-f=to]'); await pg.waitForTimeout(100);
    await pg.click('#sheet [data-act=xbook]'); await pg.waitForTimeout(200);
    eq('«📒 جهات الاتصال» بيطلب اسم واحد (قايمة الآيفون فيها البحث)', await pg.locator('#sheet [data-act=xopt]').count(), 0);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-two.png'});
    await pg.click('#sheet [data-act=xbook2]'); await pg.waitForTimeout(200);
    eq('اسم فيه كذا رقم: بيعرض الأرقام (الموبايل بس) تختار منهم', await pg.locator('#sheet [data-act=xopt]').count(), 2);
    await pg.click('#sheet [data-act=xopt][data-i="1"]'); await pg.waitForTimeout(100);
    eq('… والرقم اللي اختاره بيتكتب باسمه', await pg.innerText('#xf_tov') + '/' + await pg.innerText('#xf_ton'), '01551099080/أحمد');
    await pg.evaluate(() => delete navigator.contacts);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-pick.png'});
    // فودافون رفضت علشان الرقم مفيهوش محفظة: كلام مفهوم، وزرار لرقم تاني، وتحذير قبل ما يتبعت تاني
    await pg.evaluate(() => {
      document.getElementById('sheetBg').click();
      const d = JSON.parse(WalletView.getData()), at = Date.now(), w = (d.xfer.accounts.filter(a => a.own === '01000000001')[0] || d.xfer.accounts[0]).w; window.__was = JSON.stringify(d);
      const x = {id: 'nw1', to: '01155555555', a: 2250, st: 'run', from: 'iphone', at, w, msg: ''};
      d.xfer.list = [x].concat(d.xfer.list || []); App.setData(JSON.stringify(d));
      x.st = 'fail'; x.msg = 'رسالة Vodafone عفوا لا يوجد محفظة مسجلة لهذا الرقم للتحويل ليها'; App.setData(JSON.stringify(d));
    });
    await pg.waitForTimeout(400);
    eq('النتيجة بتتقال على الصفحة أول ما توصل', /ماتمش: 2,250 ج/.test(await pg.innerText('#toast')), true);
    eq('رقم من غير محفظة: كلام مفهوم', /مفيهوش محفظة متسجلة.*مفيش فلوس خرجت/.test(await pg.innerText('#xnow')), true);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-nowallet.png'});
    await pg.click('#xnow [data-act=xother]'); await pg.waitForTimeout(300);
    eq('«حوّل نفس المبلغ لرقم تاني»: المبلغ مكتوب والرقم فاضي', [await pg.innerText('#xf_av'), await pg.evaluate(() => document.getElementById('xf_tov').classList.contains('ph'))], ['2,250', true]);
    for (const c of '01155555555') await pg.click('#sheet [data-act=xk][data-d="' + c + '"]');
    eq('… ولو كتبه تاني بيتحذر', /مفيهوش محفظة/.test(await pg.innerText('#xf_ton')), true);
    await pg.click('#sheet [data-act=xnext]'); await pg.waitForTimeout(200);
    eq('… وقبل الرقم السري كمان', /رفضت الرقم ده/.test(await pg.innerText('#sheet')), true);
    await pg.evaluate(() => { document.getElementById('sheetBg').click(); App.setData(window.__was); }); await pg.waitForTimeout(300);
    await pg.click('[data-act=xfer]'); await pg.waitForTimeout(300);
    // paste: the number copied, even inside words
    await pg.evaluate(() => Object.defineProperty(navigator, 'clipboard', {configurable: true, value: {readText: () => Promise.resolve('ابعت على ٠١٠٠ ٥١٧ ٤٦٤٤ ضروري')}}));
    await pg.click('#sheet [data-act=xfield][data-f=to]'); await pg.click('#sheet [data-act=xpaste]'); await pg.waitForTimeout(200);
    eq('لصق: بيطلّع الرقم من الكلام', await pg.innerText('#xf_tov'), '01005174644');
    // hold ⌫: one after another, not a tap per digit
    await pg.click('#sheet [data-act=xfield][data-f=to]');
    const del = await pg.locator('#sheet [data-act=xkdel]').boundingBox();
    await pg.mouse.move(del.x + del.width / 2, del.y + del.height / 2); await pg.mouse.down(); await pg.waitForTimeout(1500); await pg.mouse.up();
    eq('الضغط على ⌫ وسيبه بيمسح الرقم كله', await pg.evaluate(() => document.getElementById('xf_tov').classList.contains('ph')), true);
    await pg.click('#sheet [data-act=xkdel]'); await pg.waitForTimeout(100);
    await pg.click('#sheet [data-act=xfield][data-f=to]'); await pg.waitForTimeout(100);
    await keys('01012345678'); await keys('20');
    await pg.click('[data-act=xnext]'); await pg.waitForTimeout(300); await keys('654321'); await pg.click('[data-act=xgo]');
    await pg.waitForFunction(() => document.getElementById('sheet').innerText.includes('صحّي الأندرويد'), null, {timeout: 6000}).catch(() => {});
    const wake = await pg.getAttribute('#sheet a.btn', 'href').catch(() => null);
    eq('الآيفون بيجهّز رسالة الصحيان لرقم الأندرويد', wake, 'sms:01000000001&body=' + encodeURIComponent('🔔 محافظي: طلب تحويل'));
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-wake.png'});
    await pg.evaluate(() => document.getElementById('sheetBg').click());
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});
    // الرسايل على الآيفون: تبويب لكل خط، والمحادثة بتتفتح برسايلها (للقراية بس)
    eq('عدد الرسايل الجديدة ظاهر على «الرسايل» تحت', (await pg.innerText('#nav [data-t=sms] .badge')).trim(), '1');
    await tab(pg, 'sms');
    eq('الرسايل فيها تبويب لكل خط', await pg.locator('[data-act=smstab]').count(), 2);
    await pg.click('[data-act=smstab][data-sub="5"]'); await pg.waitForTimeout(300);
    eq('تبويب خط 2 فيه محادثاته بس', (await pg.innerText('body')).includes('أحمد') && !(await pg.innerText('body')).includes('تم استلام مبلغ 7000 جنيه من رقم 01011112222'), true);
    await pg.click('[data-act=smstab][data-sub="3"]'); await pg.waitForTimeout(300);
    eq('فلاتر الرسايل (محافظ / أكواد…)', (await pg.locator('[data-act=smskind]').allInnerTexts()).join('|').includes('محافظ'), true);
    await pg.click('[data-act=smskind][data-k="o"]'); await pg.waitForTimeout(200);
    eq('فلتر الأكواد بيعرض الأكواد بس', (await pg.locator('[data-act=chat]').count()) === 1 && (await pg.innerText('body')).includes('CIB'), true);
    await pg.click('[data-act=smskind][data-k="all"]'); await pg.waitForTimeout(200);
    await pg.click('[data-act=chat] >> nth=0'); await pg.waitForTimeout(400);
    eq('زرار الرجوع ظاهر فوق في المحادثة على الآيفون', await pg.isVisible('.back'), true);
    const chatTxt = await pg.innerText('body');
    eq('المحادثة بتتفتح برسايلها', chatTxt.includes('رسالة أقدم على خط 1') && chatTxt.includes('تم استلام مبلغ 7000'), true);
    await pg.screenshot({path: (process.env.SHOT || '/tmp/wallet') + '-sms.png'});
    // رجوع زي الآيفون: رجوع المتصفح (السحب) بيرجع شاشة
    await pg.goBack(); await pg.waitForTimeout(400);
    eq('الرجوع بيرجع لقايمة الرسايل', (await pg.innerText('body')).includes('رسالة جديدة') && await pg.locator('[data-act=smstab]').count() === 2, true);
    // المحادثة اللي اتفتحت على الآيفون بقت مقروءة: هنا على طول، والأندرويد بيتطلب منه يعلّمها مقروءة لحد آخر رسالة اتشافت
    eq('المحادثة اللي اتفتحت مبقاش عليها علامة جديدة', await pg.locator('[data-act=smstab][data-sub="3"] .cnt, .th.un').count(), 0);
    eq('… وخط 1 بقى «مفيش جديد»', (await pg.innerText('[data-act=smstab][data-sub="3"]')).includes('مفيش جديد'), true);
    await pg.waitForTimeout(2000);
    let rds = (await (await fetch(C, {headers: phone()})).json()).cmds.map(x => openCmd(L.key, Buffer.from(x.b, 'base64url'))).filter(x => x && x.k === 'read');
    eq('طلب «اتقرت» راح للأندرويد مقفول، للمحادثة دي بس ولحد آخر رسالة اتشافت', rds.length === 1 && rds[0].list.length === 1 && rds[0].list[0].th === '11' && rds[0].list[0].a === 'VF-Cash' && rds[0].list[0].upto > Date.now() - 3600000, true);
    await pg.evaluate(() => App.reload()); await pg.waitForTimeout(800);
    eq('… والأندرويد لسه مرفعش: فاضلة مقروءة على الآيفون', await pg.locator('.th.un').count(), 0);
    await pg.waitForTimeout(1800);
    eq('… ومبيبعتش الطلب تاني', (await (await fetch(C, {headers: phone()})).json()).cmds.length, 1);
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});
    // إرسال رسالة من الآيفون: بتتقفل وتتبعت للأندرويد يبعتها من خطه
    await pg.click('[data-act=smstab][data-sub="5"]'); await pg.waitForTimeout(200);
    await pg.click('[data-act=chat] >> nth=0'); await pg.waitForTimeout(400);
    await pg.fill('#smsText', 'تمام شكراً'); await pg.click('[data-act=send]'); await pg.waitForTimeout(1200);
    const ls = await (await fetch(C, {headers: phone()})).json();
    const sc = ls.cmds.length && openCmd(L.key, Buffer.from(ls.cmds[ls.cmds.length - 1].b, 'base64url'));
    eq('الرسالة اتقفلت واتبعتت للأندرويد', sc && [sc.k, sc.to, sc.body, sc.sub].join('|'), 'sms|+201099990000|تمام شكراً|5');
    eq('… وظاهرة «بيتبعت» في المحادثة', (await pg.innerText('body')).includes('تمام شكراً'), true);
    await fetch(C + '?upto=999', {method: 'DELETE', headers: phone()});
    await pg.evaluate(() => document.getElementById('sheetBg').click()); await pg.waitForTimeout(200);
    await pg.click('[data-act=back]'); await pg.waitForTimeout(200); await tab(pg, 'home');
    // حاجة ناقصة على الأندرويد: الآيفون بيقول هي إيه بالظبط، وتنبيه واحد بس
    const lost = sample(8713.7); Object.assign(lost.data.xfer, {ready: false, need: 'off', lost: true});
    await fetch(S, {method: 'PUT', headers: phone(), body: seal(L.key, 1, zlib.gzipSync(Buffer.from(JSON.stringify(lost))))});
    await pg.evaluate(() => App.reload());
    await pg.waitForFunction(() => document.querySelector('#app .alert'), null, {timeout: 8000}).catch(() => {});
    eq('لما «التحويل التلقائي» يتقفل: الآيفون بيقول اسمه، في تنبيه واحد', await pg.locator('#app .alert, #app .minibat').count() + '/' + /«التحويل التلقائي» اتقفل على الأندرويد/.test(await pg.innerText('#app .alert').catch(() => '')), '1/true');
    await pg.click('[data-act=how]'); await pg.waitForTimeout(300);
    eq('… والخطوات بتفتح', /صلّحه[\s\S]*إمكانية الوصول[\s\S]*محافظي: التحويل التلقائي/.test(await pg.innerText('#sheet')), true);
    await pg.evaluate(() => document.getElementById('sheetBg').click()); await pg.waitForTimeout(300);
    const older = sample(8713.7); older.data.xfer.ready = false;   // an Android that hasn't taken the update yet only says "not ready"
    await fetch(S, {method: 'PUT', headers: phone(), body: seal(L.key, 1, zlib.gzipSync(Buffer.from(JSON.stringify(older))))});
    await pg.evaluate(() => App.reload());
    await pg.waitForFunction(() => /التحويل واقف/.test((document.querySelector('#app .alert') || {}).textContent || ''), null, {timeout: 8000}).catch(() => {});
    eq('ومع نسخة قديمة على الأندرويد: بيقول التحويل واقف وغالباً من إيه', /التحويل واقف[\s\S]*غالباً «التحويل التلقائي»/.test(await pg.innerText('#app .alert').catch(() => '')), true);
    // تحديث من الموبايل بيوصل لوحده
    await fetch(S, {method: 'PUT', headers: phone(), body: snap(L.key, 9999)});
    await pg.evaluate(() => App.reload());
    await pg.waitForFunction(() => document.body.innerText.includes('9,999'), null, {timeout: 8000}).catch(() => {});
    eq('الرقم الجديد وصل', (await pg.innerText('body')).includes('9,999'), true);
    eq('مفيش رسالة «من الأندرويد بس» مع كل تحديث', await pg.evaluate(() => document.getElementById('toast').className.includes('show') && document.getElementById('toast').textContent.includes('الأندرويد بس')), false);
    // والإشعارات شغالة كمان: الصفحة بتجيب الجديد لوحدها من غير ما حد يدوس (كانت بتستنى الإشعار بس)
    await fetch(S, {method: 'PUT', headers: phone(), body: snap(L.key, 4321)});
    await pg.waitForFunction(() => document.body.innerText.includes('4,321'), null, {timeout: 25000}).catch(() => {});
    eq('الحساب الجديد بيظهر لوحده والصفحة مفتوحة', (await pg.innerText('body')).includes('4,321'), true);
    eq('قفل اللينك', (await fetch(S, {method: 'DELETE', headers: phone()})).status, 200);
    eq('بعد القفل مفيش حاجة', (await fetch(S, {headers: viewer()})).status, 404);
    await pg.evaluate(() => App.reload()); await pg.waitForTimeout(800);
    eq('الصفحة بتقول اللينك اتقفل', (await pg.innerText('#vnote')).includes('اتقفل'), true);
    const p2 = await (await br.newContext({...devices['iPhone 13']})).newPage();
    await p2.goto(U + '/'); await p2.waitForTimeout(500);
    eq('من غير لينك بيقول افتحه من التطبيق', (await p2.innerText('body')).includes('شوفه من موبايل تاني'), true);
    eq('مفيش أخطاء في الصفحة', errs, []);
    await androidPage(br);
    await br.close();
  } catch (e) { fail++; console.log('  ✖ ' + e.stack); }
  finally { try { process.kill(-w.pid); } catch (e) {} ps.close(); }
  console.log(`\n${pass} نجحت، ${fail} فشلت`);
  process.exit(fail ? 1 : 0);
})();
