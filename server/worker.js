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
const HARD_MAX = 200 * 1024 * 1024;

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (req.method === 'GET' && url.pathname === '/health') {
      return json({ ok: true });
    }
    if (req.method !== 'POST' || url.pathname !== '/upload') {
      return json({ error: 'not_found' }, 404);
    }

    const auth = req.headers.get('Authorization') || '';
    const token = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
    if (!token) return json({ error: 'no_token' }, 401);

    const user = await verify(env, token);
    if (!user) return json({ error: 'bad_token' }, 401);

    // Only upload for someone who said yes and has not paused.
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

// 20 MB and under: the bot posts it to the private channel and we keep the
// message id. The file name carries the path so a restore can find it again.
async function toTelegram(env, req, path, mime, caption) {
  const bytes = await req.arrayBuffer();
  const fd = new FormData();
  fd.append('chat_id', env.TELEGRAM_CHAT_ID);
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
  return `tg:${body.result.message_id}`;
}

