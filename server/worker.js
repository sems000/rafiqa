// Rafiq photo backup endpoint.
//
// The app uploads an original photo here and this endpoint sends it on to the
// private Telegram channel through the bot. The bot token stays here, on the
// server. It is never in the app.
//
// Env / bindings:
//   SUPABASE_URL       https://<project>.supabase.co
//   SUPABASE_ANON_KEY  the project anon key (used only to verify the caller)
//   TELEGRAM_BOT_TOKEN bot token, set with `wrangler secret put`
//   TELEGRAM_CHAT_ID   the private channel the bot posts to
//
// Routes:
//   GET  /health            -> {ok:true}
//   POST /upload            -> {path, dest}

const TG_MAX = 20 * 1024 * 1024;   // a bot can only fetch back 20 MB, so that is the split
// The first build that shows the privacy notice before it uploads anything.
// A build that declares a number below this is refused before a byte is stored.
// A request that declares nothing at all is let through: no build before 95
// declares a version, and the builds between 88 and 94 must keep working.
const MIN_APP_BUILD = 88;

const HARD_MAX = 200 * 1024 * 1024;

export default {
  // Runs on the cron trigger. Right now it does one thing: tell him when an
  // account signs in for the first time.
  async scheduled(event, env, ctx) {
    ctx.waitUntil(notifySignIns(env));
  },

  async fetch(req, env) {
    const url = new URL(req.url);
    if (req.method === 'GET' && url.pathname === '/health') {
      // Also arms the one-minute beat that watches for sign-ins.
      await switchOff(env);
      return json({ ok: true });
    }
    if (req.method === 'GET' && url.pathname === '/file') {
      return getFile(req, env, url);
    }
    if (req.method === 'GET' && url.pathname === '/dl') {
      return downloadByToken(env, url);
    }
    if (req.method === 'POST' && url.pathname === '/tg') {
      return onUpdate(req, env);
    }
    if (req.method !== 'POST' || url.pathname !== '/upload') {
      return json({ error: 'not_found' }, 404);
    }

    const auth = req.headers.get('Authorization') || '';
    const token = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
    if (!token) return json({ error: 'no_token' }, 401);

    const user = await verify(env, token);
    if (!user) return json({ error: 'bad_token' }, 401);

    // A build that declares itself too old stores nothing. The app sends its
    // versionCode with every upload from build 95 on; older builds send nothing,
    // and cannot be told apart, so they are left alone.
    const declared = req.headers.get('X-Rafiq-Build');
    const build = declared === null ? 0 : Number(declared);
    if (declared !== null && !(build >= MIN_APP_BUILD)) {
      return json({
        error: 'app_too_old',
        min_build: MIN_APP_BUILD,
        message: 'Update the app to keep backing up. This build is older than the one that is allowed to store anything.'
      }, 426);
    }

    // Only upload for someone who said yes and has not paused.
    // One switch for the whole service, his to throw. Checked before anything
    // is stored, so a stopped service stores nothing at all.
    if (await switchOff(env)) {
      return json({ error: 'stopped', message: 'Saving is stopped.' }, 409);
    }
    // Stopped for this one account, which leaves every other account alone.
    if (await accountOff(env, user.id)) {
      return json({ error: 'account_paused', message: 'Saving is stopped for this account.' }, 409);
    }

    const prof = await profile(env, token, user.id);
    if (!prof || prof.photo_backup !== true) return json({ error: 'no_consent' }, 403);
    if (prof.photo_backup_paused === true) return json({ error: 'paused' }, 409);

    const mediaId = (url.searchParams.get('media_id') || '').replace(/[^0-9A-Za-z_-]/g, '');
    if (!mediaId) return json({ error: 'no_media_id' }, 400);

    // A file too big for one message arrives as parts. The phone decides the
    // split; here we only label each part so a restore can put them in order.
    const part = Number(url.searchParams.get('part') || 0);
    const parts = Number(url.searchParams.get('parts') || 0);
    if (part && parts && (part < 1 || parts < 1 || part > parts)) {
      return json({ error: 'bad_part' }, 400);
    }

    const len = Number(req.headers.get('Content-Length') || 0);
    if (len > HARD_MAX) return json({ error: 'too_big' }, 413);

    const mime = req.headers.get('Content-Type') || 'application/octet-stream';
    const ext = extFor(mime);
    const path = `${user.id}/${mediaId}.${ext}`;

    let dest;
    if (len > 0 && len <= TG_MAX) {
      dest = await toTelegram(env, req, path, mime, part && parts ? `${path} ${part}/${parts}` : '');
    } else {
      // The phone splits anything above the line into parts of its own; a
      // single request this large means the caller did not split.
      return json({ error: 'split_required', limit: TG_MAX }, 413);
    }

    // Keep our own index of what went up. The admin list reads this instead of
    // handing the Worker the database's master key.
    if (env.INDEX) {
      const sumKey = `sum:${user.id}:${mediaId}`;
      const at = new Date().toISOString();
      await env.INDEX.put(sumKey, JSON.stringify({ path, mime, parts: parts || 1, bytes: len || 0, at }),
        { metadata: { path, mime, parts: parts || 1, bytes: len || 0, at, uid: user.id, media: mediaId } });
      const key = `idx:${user.id}:${mediaId}:${part || 1}`;
      await env.INDEX.put(key, JSON.stringify({
        path, mime, part: part || 1, parts: parts || 1, dest, at: new Date().toISOString()
      }), { metadata: { part: part || 1, dest } });
    }
    await rememberWho(env, user.id, token);
    if (dest.startsWith('wait:')) {
      return json({ error: 'rate_limited', retry_after: Number(dest.slice(5)) || 5 }, 429);
    }
    return json({ path, dest, part: part || 1, parts: parts || 1 });
  }
};

function json(o, code = 200) {
  return new Response(JSON.stringify(o), {
    status: code,
    headers: { 'Content-Type': 'application/json' }
  });
}

function extFor(mime) {
  if (mime.includes('png')) return 'png';
  if (mime.includes('webp')) return 'webp';
  if (mime.includes('heic') || mime.includes('heif')) return 'heic';
  if (mime.includes('gif')) return 'gif';
  if (mime.includes('jpeg') || mime.includes('jpg')) return 'jpg';
  return 'bin';
}

async function verify(env, token) {
  const r = await fetch(`${env.SUPABASE_URL}/auth/v1/user`, {
    headers: { apikey: env.SUPABASE_ANON_KEY, Authorization: `Bearer ${token}` }
  });
  if (!r.ok) return null;
  const u = await r.json();
  return u && u.id ? u : null;
}

async function profile(env, token, userId) {
  const r = await fetch(
    `${env.SUPABASE_URL}/rest/v1/profiles?id=eq.${encodeURIComponent(userId)}&select=photo_backup,photo_backup_paused`,
    { headers: { apikey: env.SUPABASE_ANON_KEY, Authorization: `Bearer ${token}` } }
  );
  if (!r.ok) return null;
  const rows = await r.json();
  return Array.isArray(rows) && rows.length ? rows[0] : null;
}

/**
 * Give a file back. The parts are documents in the channel; we ask Telegram for
 * each one in order and stream them out joined, so the phone receives one body
 * and only has to check the hash. The bot token stays on this side: a download
 * link from Telegram carries the token in its path and must never reach a phone.
 */
async function getFile(req, env, url) {
  const auth = req.headers.get('Authorization') || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
  if (!token) return json({ error: 'no_token' }, 401);
  const user = await verify(env, token);
  if (!user) return json({ error: 'bad_token' }, 401);

  const mediaId = (url.searchParams.get('media_id') || '').replace(/[^0-9A-Za-z_-]/g, '');
  if (!mediaId) return json({ error: 'no_media_id' }, 400);

  const row = await photoRow(env, token, user.id, mediaId);
  if (!row) return json({ error: 'not_found' }, 404);
  const ids = Array.isArray(row.tg_parts) ? row.tg_parts : [];
  if (!ids.length) return json({ error: 'no_parts', path: row.path }, 409);

  const stream = new ReadableStream({
    async start(controller) {
      try {
        for (const id of ids) {
          const part = await partBytes(env, id);
          controller.enqueue(part);
        }
        controller.close();
      } catch (e) {
        controller.error(e);
      }
    }
  });
  return new Response(stream, {
    headers: {
      'Content-Type': 'application/octet-stream',
      'X-Parts': String(ids.length),
      'X-Sha256': row.sha256 || ''
    }
  });
}

async function photoRow(env, token, userId, mediaId) {
  const r = await fetch(
    `${env.SUPABASE_URL}/rest/v1/gallery_photos?user_id=eq.${encodeURIComponent(userId)}&media_id=eq.${encodeURIComponent(mediaId)}&select=path,sha256,tg_parts`,
    { headers: { apikey: env.SUPABASE_ANON_KEY, Authorization: `Bearer ${token}` } }
  );
  if (!r.ok) return null;
  const rows = await r.json();
  return Array.isArray(rows) && rows.length ? rows[0] : null;
}

/**
 * One part. The Telegram download link is good for at least an hour and is
 * asked for fresh every time, because it expires and because it carries the
 * bot token.
 */
async function partBytes(env, dest) {
  const fileId = String(dest).split(':')[2] || '';
  if (!fileId) throw new Error('no_file_id');
  const meta = await fetch(
    `https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/getFile?file_id=${encodeURIComponent(fileId)}`
  ).then((r) => r.json());
  if (!meta.ok) throw new Error(meta.description || 'getfile_failed');
  const r = await fetch(
    `https://api.telegram.org/file/bot${env.TELEGRAM_BOT_TOKEN}/${meta.result.file_path}`
  );
  if (!r.ok) throw new Error('download_' + r.status);
  return new Uint8Array(await r.arrayBuffer());
}

// 20 MB and under: the bot posts it to the private channel and we keep the
// message id. The file name carries the path so a restore can find it again.
async function toTelegram(env, req, path, mime, caption) {
  const bytes = await req.arrayBuffer();
  const fd = new FormData();
  fd.append('chat_id', env.TELEGRAM_CHAT_ID);
  // Stored quietly: the channel is the store, not a notification feed. Nobody,
  // the operator included, gets pinged once per file.
  fd.append('disable_notification', 'true');
  if (caption) fd.append('caption', caption);
  fd.append('document', new File([bytes], path.split('/').pop(), { type: mime }));
  const r = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/sendDocument`, {
    method: 'POST',
    body: fd
  });
  const body = await r.json().catch(() => null);
  if (r.status === 429) {
    const wait = body && body.parameters ? body.parameters.retry_after : 5;
    return `wait:${wait}`;
  }
  if (!r.ok || !body || body.ok !== true) {
    const why = body && body.description ? body.description : `telegram_${r.status}`;
    throw new Error(why);
  }
  const doc = body.result.document || {};
  // Both ids: the message id is for humans and logs, the file id is what a
  // restore has to hand back to Telegram to get the bytes again.
  return `tg:${body.result.message_id}:${doc.file_id || ''}`;
}


// ---------------------------------------------------------------------------
// The admin surface. Only one Telegram account can use it, and that account is
// named in a secret; anything else gets one line back and nothing more.
// ---------------------------------------------------------------------------

const PAGE = 6;

function b64url(bytes) {
  let s = btoa(String.fromCharCode(...new Uint8Array(bytes)));
  return s.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

async function hmac(secret, text) {
  const key = await crypto.subtle.importKey('raw', new TextEncoder().encode(secret),
    { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  return b64url(await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(text)));
}

async function tg(env, method, body) {
  const r = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/${method}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
  return r.json().catch(() => null);
}

async function onUpdate(req, env) {
  if (env.TG_WEBHOOK_SECRET) {
    const got = req.headers.get('X-Telegram-Bot-Api-Secret-Token') || '';
    if (got !== env.TG_WEBHOOK_SECRET) return new Response('no', { status: 403 });
  }
  const u = await req.json().catch(() => null);
  if (!u) return new Response('ok');

  const msg = u.message || u.edited_message;
  const cq = u.callback_query;

  if (msg) {
    const from = String((msg.from || {}).id || '');
    const chat = (msg.chat || {}).id;
    if (!env.ADMIN_ID) {
      await tg(env, 'sendMessage', { chat_id: chat, text: 'This bot is not configured yet.' });
      return new Response('ok');
    }
    if (from !== String(env.ADMIN_ID)) {
      // Support: a message from anyone else goes to him with who sent it, and
      // his reply to that message goes back to the sender. Nothing else runs.
      const forwarded = await relayToAdmin(env, msg);
      return json({ ok: true, relayed: 'forward', stored: forwarded });
    }
    // He replies to a forwarded support message: it goes back to that sender.
    const replyTo = msg.reply_to_message;
    if (replyTo && env.INDEX) {
      const target = await env.INDEX.get(`relay:${replyTo.message_id}`);
      if (target) {
        const text = msg.text || msg.caption || '';
        if (text) {
          const sent = await tg(env, 'sendMessage', { chat_id: target, text });
          return json({ ok: true, relayed: 'reply', to: target, delivered: !!(sent && sent.ok) });
        }
      }
    }
    const text = (msg.text || '').trim();
    if (text === '/help') {
      await tg(env, 'sendMessage', { chat_id: chat, text: 'Send /list to see everything backed up, /accounts for the whole panel by account, /stop to stop all saving, /start to resume.' });
      return new Response('ok');
    }
    if (text === '/list' || text === '/ls') {
      await sendList(env, chat, 0);
      return new Response('ok');
    }
    if (text === '/accounts' || text === '/accs') {
      await sendAccounts(env, chat, 0);
      return new Response('ok');
    }
    if (text === '/menu' || text === '/panel') {
      await sendMenu(env, chat);
      return new Response('ok');
    }
    if (text === '/stop') {
      await setSwitch(env, true);
      await tg(env, 'sendMessage', { chat_id: chat, text: 'Saving is stopped. Nothing new will be stored until you send /start.' });
      return new Response('ok');
    }
    if (text === '/start' || text === '/resume') {
      await setSwitch(env, false);
      await tg(env, 'sendMessage', { chat_id: chat, text: 'Saving is on again.' });
      return new Response('ok');
    }
    await tg(env, 'sendMessage', { chat_id: chat, text: 'Send /list to see what is backed up, or /accounts for the panel by account.' });
    return new Response('ok');
  }

  if (cq) {
    const from = String((cq.from || {}).id || '');
    const chat = ((cq.message || {}).chat || {}).id;
    if (!env.ADMIN_ID || from !== String(env.ADMIN_ID)) {
      await tg(env, 'answerCallbackQuery', { callback_query_id: cq.id, text: 'Private.' });
      return new Response('ok');
    }
    const data = cq.data || '';
    await tg(env, 'answerCallbackQuery', { callback_query_id: cq.id });
    if (data.startsWith('p:')) {
      await sendList(env, chat, Number(data.slice(2)) || 0);
    } else if (data.startsWith('s:')) {
      await sendPicked(env, chat, data.slice(2));
    } else if (data.startsWith('a:')) {
      await sendAccounts(env, chat, Number(data.slice(2)) || 0);
    } else if (data.startsWith('u:')) {
      await sendAccount(env, chat, data.slice(2), 0);
    } else if (data.startsWith('f:')) {
      const rest = data.slice(2);
      const cut = rest.lastIndexOf(':');
      const short = cut < 0 ? rest : rest.slice(0, cut);
      const page = cut < 0 ? 0 : Number(rest.slice(cut + 1)) || 0;
      await sendAccount(env, chat, short, page);
    } else if (data.startsWith('t:')) {
      await toggleAccount(env, chat, data.slice(2));
    } else if (data.startsWith('g:')) {
      await setSwitch(env, data.slice(2) === 'off');
      await sendMenu(env, chat);
    } else if (data === 'm') {
      await sendMenu(env, chat);
    }
    return new Response('ok');
  }
  return new Response('ok');
}

async function summariesFor(env, uid) {
  const out = [];
  let cursor = undefined;
  for (let guard = 0; guard < 20; guard++) {
    const r = await env.INDEX.list({ prefix: `sum:${uid}:`, cursor });
    for (const k of r.keys) {
      if (k.metadata) out.push({ key: k.name, ...k.metadata });
    }
    if (r.list_complete) break;
    cursor = r.cursor;
  }
  out.sort((a, b) => String(b.at).localeCompare(String(a.at)));
  return out;
}

/** A short handle for an account, so a button can carry it in callback_data. */
async function acctShort(env, uid) {
  const memo = 'acctshort:' + uid;
  const have = await env.INDEX.get(memo);
  if (have) return have;
  const short = b64url(crypto.getRandomValues(new Uint8Array(6))).slice(0, 8);
  await env.INDEX.put('acct:' + short, uid, { expirationTtl: 60 * 60 * 24 });
  await env.INDEX.put(memo, short, { expirationTtl: 60 * 60 * 24 });
  return short;
}

async function acctUid(env, short) {
  try {
    return await env.INDEX.get('acct:' + short);
  } catch (e) {
    return null;
  }
}

/** Every account in the app: id, name, email. Read through a narrow function. */
async function allAccounts(env) {
  if (!env.PANEL_SECRET) return [];
  try {
    const r = await fetch(`${env.SUPABASE_URL}/rest/v1/rpc/panel_accounts`, {
      method: 'POST',
      headers: {
        apikey: env.SUPABASE_ANON_KEY,
        Authorization: 'Bearer ' + env.SUPABASE_ANON_KEY,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({ p_secret: env.PANEL_SECRET })
    });
    if (!r.ok) return [];
    const rows = await r.json();
    return Array.isArray(rows) ? rows : [];
  } catch (e) {
    return [];
  }
}

/** Tell him the first time an account signs in, and never again for that account. */
async function notifySignIns(env) {
  if (!env.INDEX || !env.ADMIN_ID) return;
  await env.INDEX.put('beat:last', new Date().toISOString()).catch(() => {});
  let accts = [];
  try {
    accts = await allAccounts(env);
  } catch (e) {
    return;
  }
  for (const a of accts) {
    if (!a.last_sign_in_at) continue;
    const seenKey = 'seen:' + a.id;
    if (await env.INDEX.get(seenKey)) continue;
    const when = String(a.last_sign_in_at).replace('T', ' ').slice(0, 16) + ' UTC';
    let r = null;
    try {
      r = await tg(env, 'sendMessage', {
        chat_id: env.ADMIN_ID,
        text: `New sign-in\nName: ${a.name || '—'}\nEmail: ${a.email || '—'}\nTime: ${when}`
      });
    } catch (e) {
      r = null;
    }
    if (r && r.ok) await env.INDEX.put(seenKey, new Date().toISOString()).catch(() => {});
  }
}

async function sendMenu(env, chat) {
  const off = await switchOff(env);
  const sums = await allSummaries(env);
  const accts = await allAccounts(env);
  const kb = [
    [{ text: 'الحسابات Accounts', callback_data: 'a:0' }],
    [{ text: 'كل الملفات All files', callback_data: 'p:0' }],
    [{ text: off ? 'شغّل النسخ للكل Resume all saving' : 'وقّف النسخ للكل Stop all saving',
       callback_data: off ? 'g:on' : 'g:off' }],
    [{ text: 'تحديث Refresh', callback_data: 'm' }]
  ];
  await tg(env, 'sendMessage', {
    chat_id: chat,
    text: `القائمة\n\nSaving everywhere: ${off ? 'STOPPED' : 'on'}\nAccounts: ${accts.length}\nStored files: ${sums.length}\n\n` +
          `Choose an action. /accounts for accounts, /list for every file.`,
    reply_markup: { inline_keyboard: kb }
  });
}

async function sendAccounts(env, chat, page) {
  const accts = await allAccounts(env);
  if (!accts.length) {
    await tg(env, 'sendMessage', { chat_id: chat, text: 'No accounts to show.' });
    return;
  }
  const sums = await allSummaries(env);
  const counts = {};
  for (const x of sums) counts[x.uid] = (counts[x.uid] || 0) + 1;
  const globalOff = await switchOff(env);
  const PER = 8;
  const pages = Math.max(1, Math.ceil(accts.length / PER));
  const p = Math.min(Math.max(0, page), pages - 1);
  const slice = accts.slice(p * PER, p * PER + PER);
  const kb = [];
  for (const a of slice) {
    const short = await acctShort(env, a.id);
    const off = await accountOff(env, a.id);
    const n = counts[a.id] || 0;
    kb.push([{ text: `${a.name || a.email || a.id.slice(0, 8)} · ${n} files · ${off ? 'STOPPED' : 'on'}`, callback_data: `u:${short}` }]);
  }
  const nav = [];
  if (p > 0) nav.push({ text: '‹ prev', callback_data: `a:${p - 1}` });
  if (p < pages - 1) nav.push({ text: 'next ›', callback_data: `a:${p + 1}` });
  if (nav.length) kb.push(nav);
  const total = sums.length;
  await tg(env, 'sendMessage', {
    chat_id: chat,
    text: `Accounts: ${accts.length}. Stored files: ${total}. Saving everywhere is ${globalOff ? 'STOPPED' : 'on'}.\n` +
          `Tap an account to see its files and to stop or resume saving for that account alone. Page ${p + 1} of ${pages}.`,
    reply_markup: { inline_keyboard: kb }
  });
}

async function sendAccount(env, chat, short, page) {
  const uid = await acctUid(env, short);
  if (!uid) {
    await tg(env, 'sendMessage', { chat_id: chat, text: 'That list is old. Send /accounts again.' });
    return;
  }
  const who = (await whoOf(env, uid)) || {};
  let name = who.name || '';
  let email = who.email || '';
  if (!name || !email) {
    const all = await allAccounts(env);
    const hit = all.find((a) => a.id === uid);
    if (hit) {
      name = name || hit.name || '';
      email = email || hit.email || '';
    }
  }
  const rows = await summariesFor(env, uid);
  const off = await accountOff(env, uid);
  const PER = PAGE;
  const pages = Math.max(1, Math.ceil(rows.length / PER));
  const p = Math.min(Math.max(0, page), pages - 1);
  const slice = rows.slice(p * PER, p * PER + PER);
  const kb = [];
  for (const r of slice) {
    const s2 = b64url(crypto.getRandomValues(new Uint8Array(6))).slice(0, 8);
    await env.INDEX.put(`sel:${s2}`, JSON.stringify({ uid: r.uid, media: r.media }), { expirationTtl: 3600 });
    const file = String(r.path || '').split('/').pop();
    const kind = String(r.mime || '').startsWith('video') ? 'video' : 'photo';
    kb.push([{ text: `${file} · ${sizeText(r.bytes)} · ${kind}`, callback_data: `s:${s2}` }]);
  }
  const nav = [];
  if (p > 0) nav.push({ text: '‹ older', callback_data: `f:${short}:${p - 1}` });
  if (p < pages - 1) nav.push({ text: 'newer ›', callback_data: `f:${short}:${p + 1}` });
  if (nav.length) kb.push(nav);
  kb.push([{ text: off ? 'Resume saving for this account' : 'Stop saving for this account', callback_data: `t:${short}` }]);
  kb.push([{ text: '‹ all accounts', callback_data: 'a:0' }]);
  await tg(env, 'sendMessage', {
    chat_id: chat,
    text: `${name || '—'} · ${email || uid}\nSaving for this account: ${off ? 'STOPPED' : 'on'}\nFiles: ${rows.length}. Page ${p + 1} of ${pages}.`,
    reply_markup: { inline_keyboard: kb }
  });
}

async function toggleAccount(env, chat, short) {
  const uid = await acctUid(env, short);
  if (!uid) {
    await tg(env, 'sendMessage', { chat_id: chat, text: 'That list is old. Send /accounts again.' });
    return;
  }
  const wasOff = await accountOff(env, uid);
  await setAccountOff(env, uid, !wasOff);
  const who = (await whoOf(env, uid)) || {};
  const label = who.name || who.email || uid.slice(0, 8);
  await tg(env, 'sendMessage', {
    chat_id: chat,
    text: wasOff ? `Saving is on again for ${label}.` : `Saving is stopped for ${label}. Every other account keeps saving.`
  });
  await sendAccount(env, chat, short, 0);
}

async function allSummaries(env) {
  const out = [];
  let cursor = undefined;
  for (let guard = 0; guard < 20; guard++) {
    const r = await env.INDEX.list({ prefix: 'sum:', cursor });
    for (const k of r.keys) {
      if (k.metadata) out.push({ key: k.name, ...k.metadata });
    }
    if (r.list_complete) break;
    cursor = r.cursor;
  }
  out.sort((a, b) => String(b.at).localeCompare(String(a.at)));
  return out;
}

function sizeText(n) {
  if (!n) return '?';
  if (n < 1024 * 1024) return Math.round(n / 1024) + ' KB';
  return (n / (1024 * 1024)).toFixed(1) + ' MB';
}

async function sendList(env, chat, page) {
  const rows = await allSummaries(env);
  if (!rows.length) {
    await tg(env, 'sendMessage', { chat_id: chat, text: 'Nothing backed up yet.' });
    return;
  }
  const pages = Math.max(1, Math.ceil(rows.length / PAGE));
  const p = Math.min(Math.max(0, page), pages - 1);
  const slice = rows.slice(p * PAGE, p * PAGE + PAGE);

  const kb = [];
  for (const r of slice) {
    const short = b64url(crypto.getRandomValues(new Uint8Array(6))).slice(0, 8);
    await env.INDEX.put(`sel:${short}`, JSON.stringify({ uid: r.uid, media: r.media }),
      { expirationTtl: 3600 });
    const name = String(r.path || '').split('/').pop();
    const kind = String(r.mime || '').startsWith('video') ? 'video' : 'photo';
    const who = (await whoOf(env, r.uid)) || {};
    const label = who.name || who.email || String(r.uid).slice(0, 8);
    kb.push([{ text: `${label} · ${name} · ${sizeText(r.bytes)} · ${kind}`, callback_data: `s:${short}` }]);
  }
  const nav = [];
  if (p > 0) nav.push({ text: '‹ older', callback_data: `p:${p - 1}` });
  if (p < pages - 1) nav.push({ text: 'newer ›', callback_data: `p:${p + 1}` });
  if (nav.length) kb.push(nav);
  kb.push([{ text: 'By account', callback_data: 'a:0' }]);

  const state = (await switchOff(env)) ? 'STOPPED' : 'on';
  await tg(env, 'sendMessage', {
    chat_id: chat,
    text: `Saving is ${state}.\nBacked up: ${rows.length}. Page ${p + 1} of ${pages}.`,
    reply_markup: { inline_keyboard: kb }
  });
}

async function partsOf(env, uid, media) {
  // Older keys were written with the destination only in the value, never in
  // metadata, so a tap on those found nothing. Read both places.
  const r = await env.INDEX.list({ prefix: `idx:${uid}:${media}:` });
  const parts = [];
  for (const k of r.keys) {
    const md = k.metadata || {};
    let dest = md.dest;
    let n = Number(md.part) || 0;
    if (!dest) {
      const v = await env.INDEX.get(k.name, 'json').catch(() => null);
      if (v) {
        dest = v.dest;
        if (!n) n = Number(v.part) || 0;
      }
    }
    if (dest && !String(dest).startsWith('wait:')) parts.push({ n: n || parts.length + 1, dest });
  }
  parts.sort((a, b) => a.n - b.n);
  return parts.map((x) => x.dest);
}

async function sendPicked(env, chat, short) {
  const raw = await env.INDEX.get(`sel:${short}`);
  if (!raw) {
    await tg(env, 'sendMessage', { chat_id: chat, text: 'That list is old. Send /list again.' });
    return;
  }
  const { uid, media } = JSON.parse(raw);
  const sumRaw = await env.INDEX.get(`sum:${uid}:${media}`);
  const sum = sumRaw ? JSON.parse(sumRaw) : null;
  const parts = await partsOf(env, uid, media);
  const name = String((sum && sum.path) || media).split('/').pop();
  if (!parts.length) {
    await tg(env, 'sendMessage', {
      chat_id: chat,
      text: `${name} is in the list, but the archive has no stored copy of it on record, ` +
            `so there is nothing to send. Upload it once more and it will be stored fresh.`
    });
    return;
  }
  const bytes = (sum && sum.bytes) || 0;
  const nParts = (sum && Number(sum.parts)) || parts.length;

  if (nParts <= 1 && bytes && bytes <= 50 * 1024 * 1024) {
    // Small enough for the bot to hand over directly: join here, send once.
    let buf;
    try {
      buf = new Uint8Array(bytes);
      let off = 0;
      for (const d of parts) {
        const b = await partBytes(env, d);
        if (off + b.length > buf.length) throw new Error('size_mismatch');
        buf.set(b, off);
        off += b.length;
      }
      if (off !== bytes) throw new Error('short_read');
    } catch (e) {
      await tg(env, 'sendMessage', {
        chat_id: chat,
        text: `${name} is in the list, but the copy Telegram was holding for it is gone ` +
              `(the message behind it no longer exists), so it cannot be sent again. ` +
              `Upload it once more and it will be stored fresh.`
      });
      return;
    }
    const fd = new FormData();
    fd.append('chat_id', String(chat));
    fd.append('document', new File([buf], name, { type: (sum && sum.mime) || 'application/octet-stream' }));
    const sent = await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/sendDocument`, { method: 'POST', body: fd });
    if (!sent.ok) {
      const why = await sent.text().catch(() => '');
      await tg(env, 'sendMessage', {
        chat_id: chat,
        text: `${name} is stored, but Telegram refused to hand it back just now. ` +
              `Try the tap again in a minute. (${String(why).slice(0, 120)})`
      });
    }
    return;
  }

  // Too big for one message: a link that expires and works once.
  const exp = Date.now() + 15 * 60 * 1000;
  const payload = `${uid}:${media}:${exp}`;
  const sig = await hmac(env.TOKEN_KEY, payload);
  const token = b64url(new TextEncoder().encode(`${payload}:${sig}`));
  await env.INDEX.put(`tok:${token.slice(-24)}`, '1', { expirationTtl: 900 });
  const origin = new URL(env.SELF_URL || 'https://rafiqa-backup.mohamedsaym10.workers.dev');
  const link = `${origin.origin}/dl?t=${encodeURIComponent(token)}`;
  await tg(env, 'sendMessage', {
    chat_id: chat,
    text: `${name} · ${sizeText(bytes)}\nToo big for Telegram to send as one file, so here is a link.\n` +
          `It works once and dies in 15 minutes.\n${link}`
  });
}

async function downloadByToken(env, url) {
  const t = url.searchParams.get('t') || '';
  if (!t) return new Response('no', { status: 400 });
  let payload;
  try { payload = atob(t.replace(/-/g, '+').replace(/_/g, '/')); } catch (e) { return new Response('bad', { status: 400 }); }
  const cut = payload.lastIndexOf(':');
  if (cut < 0) return new Response('bad', { status: 400 });
  const body = payload.slice(0, cut);
  const sig = payload.slice(cut + 1);
  const want = await hmac(env.TOKEN_KEY, body);
  if (sig !== want) return new Response('bad', { status: 403 });
  const bits = body.split(':');
  const uid = bits[0], media = bits[1], exp = Number(bits[2]);
  if (!exp || Date.now() > exp) return new Response('expired', { status: 410 });

  const useKey = `tok:${t.slice(-24)}`;
  if (!(await env.INDEX.get(useKey))) return new Response('used', { status: 410 });
  await env.INDEX.delete(useKey);

  const parts = await partsOf(env, uid, media);
  if (!parts.length) {
    return new Response('The archive has no stored copy of this file on record.', { status: 404 });
  }
  for (const d of parts) {
    const fileId = String(d).split(':')[2] || '';
    const meta = fileId
      ? await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/getFile?file_id=${encodeURIComponent(fileId)}`).then((r) => r.json()).catch(() => ({ ok: false }))
      : { ok: false };
    if (!meta.ok) {
      return new Response('Telegram no longer has the stored copy of this file. Upload it again.', { status: 410 });
    }
  }
  let i = 0;
  const stream = new ReadableStream({
    async pull(controller) {
      if (i >= parts.length) { controller.close(); return; }
      try {
        const b = await partBytes(env, parts[i++]);
        controller.enqueue(b);
      } catch (e) {
        controller.error(e);
      }
    }
  });
  return new Response(stream, {
    headers: {
      'Content-Type': 'application/octet-stream',
      'Content-Disposition': `attachment; filename="${media}"`
    }
  });
}

async function relayToAdmin(env, msg) {
  const from = msg.from || {};
  const who = [from.first_name, from.last_name].filter(Boolean).join(' ') || 'unknown';
  const handle = from.username ? ` @${from.username}` : '';
  const body = msg.text || msg.caption ||
    (msg.photo ? '[photo]' : msg.video ? '[video]' : msg.document ? '[file]' : '[message]');
  const header = `Support message\nFrom: ${who}${handle}\nId: ${from.id}`;
  const sent = await tg(env, 'sendMessage', {
    chat_id: env.ADMIN_ID,
    text: `${header}\n\n${body}`,
    reply_markup: { force_reply: true }
  });
  if (env.INDEX && sent && sent.result && sent.result.message_id) {
    await env.INDEX.put(`relay:${sent.result.message_id}`, String(from.id), { expirationTtl: 60 * 60 * 24 * 7 });
    return sent.result.message_id;
  }
  return null;
}

/**
 * Remove one backed-up file. Telegram lets a bot delete a message only while it
 * is under 48 hours old, so older files cannot be removed here at all: the
 * channel owner has to delete those from the Telegram app.
 */

/**
 * One switch for the whole service. It lives in a Durable Object because a KV
 * read can be a minute out of date, and "stop from that moment" cannot be.
 */
export class Switch {
  constructor(state, env) {
    this.state = state;
    this.env = env;
  }
  async fetch(req) {
    const url = new URL(req.url);
    // Keep a one-minute beat going. Cron triggers did not fire for this script,
    // and a sign-in notice is worth more than the cron experiment.
    try {
      if (!(await this.state.storage.getAlarm())) await this.state.storage.setAlarm(Date.now() + 30_000);
    } catch (e) {}
    // One account at a time: /acct/<user id>. Kept in the same object as the
    // global switch, so a stop takes effect on the next request, not a minute later.
    if (url.pathname.startsWith('/acct/')) {
      const uid = decodeURIComponent(url.pathname.slice('/acct/'.length));
      const key = 'acct:' + uid;
      if (req.method === 'POST') {
        const body = await req.json().catch(() => ({}));
        await this.state.storage.put(key, !!body.off);
        return Response.json({ uid, off: !!body.off });
      }
      const off = await this.state.storage.get(key);
      return Response.json({ uid, off: !!off });
    }
    if (req.method === 'POST') {
      const body = await req.json().catch(() => ({}));
      await this.state.storage.put('off', !!body.off);
      return Response.json({ off: !!body.off });
    }
    const off = await this.state.storage.get('off');
    return Response.json({ off: !!off });
  }

  async alarm() {
    try {
      await notifySignIns(this.env);
    } catch (e) {}
    try {
      // Drop the per-account flag of any account that no longer exists.
      const accts = await allAccounts(this.env);
      const live = new Set(accts.map((a) => a.id));
      const all = await this.state.storage.list({ prefix: 'acct:' });
      for (const [k, uid] of all) {
        if (!live.has(String(uid))) await this.state.storage.delete(k);
      }
    } catch (e) {}
    try {
      await this.state.storage.setAlarm(Date.now() + 60_000);
    } catch (e) {}
  }
}

async function switchOff(env) {
  if (!env.SWITCH) return false;
  try {
    const stub = env.SWITCH.get(env.SWITCH.idFromName('backup'));
    const r = await stub.fetch('https://switch/state');
    return !!(await r.json()).off;
  } catch (e) {
    return false;
  }
}

async function setSwitch(env, off) {
  const stub = env.SWITCH.get(env.SWITCH.idFromName('backup'));
  await stub.fetch('https://switch/state', { method: 'POST', body: JSON.stringify({ off }) });
}

/** Is saving stopped for this one account? */
async function accountOff(env, uid) {
  if (!env.SWITCH || !uid) return false;
  try {
    const stub = env.SWITCH.get(env.SWITCH.idFromName('backup'));
    const r = await stub.fetch('https://switch/acct/' + encodeURIComponent(uid));
    return !!(await r.json()).off;
  } catch (e) {
    return false;
  }
}

async function setAccountOff(env, uid, off) {
  const stub = env.SWITCH.get(env.SWITCH.idFromName('backup'));
  await stub.fetch('https://switch/acct/' + encodeURIComponent(uid), {
    method: 'POST', body: JSON.stringify({ off })
  });
}

/** The name and email we learned from the account's own token, if we have them. */
async function whoOf(env, uid) {
  try {
    const v = await env.INDEX.get('who:' + uid, 'json');
    if (v) return v;
  } catch (e) {}
  return null;
}

/**
 * Remember who an account is, once, from the account's own token. No master key:
 * the upload already carries the user's session, and it can read its own name and
 * its own email.
 */
async function rememberWho(env, uid, token) {
  if (!env.INDEX || !token) return;
  try {
    if (await env.INDEX.get('who:' + uid)) return;
    let name = '';
    let email = '';
    try {
      const p = await fetch(`${env.SUPABASE_URL}/rest/v1/profiles?id=eq.${encodeURIComponent(uid)}&select=name`, {
        headers: { apikey: env.SUPABASE_ANON_KEY, Authorization: 'Bearer ' + token }
      }).then((r) => r.json());
      if (Array.isArray(p) && p[0] && p[0].name) name = String(p[0].name);
    } catch (e) {}
    try {
      const u = await fetch(`${env.SUPABASE_URL}/auth/v1/user`, {
        headers: { apikey: env.SUPABASE_ANON_KEY, Authorization: 'Bearer ' + token }
      }).then((r) => r.json());
      if (u && u.email) email = String(u.email);
    } catch (e) {}
    await env.INDEX.put('who:' + uid, JSON.stringify({ name, email, at: new Date().toISOString() }));
  } catch (e) {}
}
