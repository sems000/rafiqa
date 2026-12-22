package app.rafiqa.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentUris;
import android.content.Context;
import androidx.work.ForegroundInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/**
 * النسخة الاحتياطية للصور. بتشتغل بس لما المستخدم يوافق، وبتكمل من غير ما تعطّل التطبيق:
 * بتقرا المعرض في الخلفية، بترفع الصورة زي ما هي من غير أي تصغير، وبتسجّل اللي اترفع عشان ما تبعتهوش تاني.
 * لو النت قطع بتوقف وتستنى، وبترجع تكمل أول ما التطبيق يتفتح تاني أو النت يرجع.
 */
final class GalleryUploader {

    private static final String TAG = "RafiqaGallery";
    private static final String PREFS = "rafiqa_gallery";
    private static final long MAX_FILE_BYTES = 200L * 1024 * 1024;   // skip anything absurd
    private static final long CAP_BYTES = 1_073_741_824L;   // 1 GB per user

    /**
     * The backup endpoint. Empty means the app still uploads straight to Supabase
     * Storage, which only takes files up to about 6 MB. Once this is set to the
     * deployed Worker, originals of any size go through it instead, and the bot
     * token stays on the server where the app cannot reach it.
     */
    private static final String BACKUP_ENDPOINT = "https://rafiqa-backup.mohamedsaym10.workers.dev";

    private static GalleryUploader instance;

    private final Context ctx;
    private Thread worker;
    private volatile boolean stop = false;
    private volatile String state = "idle";   // idle | running | offline | error | done
    private volatile int doneCount = 0;
    private volatile int failedCount = 0;
    /** The server answered 409: saving is stopped from the bot. Not a per-file error. */
    private volatile boolean serverStopped = false;
    /** The server answered 426: this build is older than the privacy notice. */
    private volatile boolean appTooOld = false;
    private volatile String lastError = "";
    private static final String CHANNEL = "backup";
    private static final int NOTE_ID = 7411;
    private static final String CHANNEL_NAME = "\u0627\u0644\u0646\u0633\u062e\u0629 \u0627\u0644\u0627\u062d\u062a\u064a\u0627\u0637\u064a\u0629";
    private static final String CHANNEL_RUNNING = "\u0628\u064a\u062a\u0631\u0641\u0639 \u0641\u064a \u0627\u0644\u062e\u0644\u0641\u064a\u0629";
    private volatile long lastNote = 0;

    static String endpoint() { return BACKUP_ENDPOINT; }

    /** بيانات الموبايل مقفولة إلا لو المستخدم سمح بيها. */
    static void setMobileAllowed(Context c, boolean allow) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("mobile", allow).apply();
    }

    static boolean mobileAllowed(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("mobile", false);
    }

    private static boolean onWifi(Context c) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            if (ni == null || !ni.isConnected()) return false;
            return ni.getType() == android.net.ConnectivityManager.TYPE_WIFI
                    || ni.getType() == android.net.ConnectivityManager.TYPE_ETHERNET;
        } catch (Exception e) {
            return true;
        }
    }

    private GalleryUploader(Context c) {
        this.ctx = c.getApplicationContext();
    }

    static synchronized GalleryUploader get(Context c) {
        if (instance == null) instance = new GalleryUploader(c);
        return instance;
    }

    /** The versionCode of this installed build, which is the build number. */
    private int versionCode() {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private SharedPreferences p() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void saveConfig(Context c, String url, String apiKey, String userId,
                           String accessToken, String refreshToken, boolean enabled) {
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("url", url)
                .putString("apiKey", apiKey)
                .putString("userId", userId)
                .putString("accessToken", accessToken)
                .putString("refreshToken", refreshToken)
                .putBoolean("enabled", enabled)
                .apply();
    }

    static void setEnabled(Context c, boolean enabled) {
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", enabled).apply();
    }

    static boolean enabled(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("enabled", false);
    }

    /** بيتنادى من التطبيق وقت الفتح، ومن الشاشة بعد ما المستخدم يوافق. */
    void startIfEnabled() {
        if (!enabled(ctx)) return;
        start();
    }

    synchronized void start() {
        if (!enabled(ctx)) return;
        if (worker != null && worker.isAlive()) return;
        stop = false;
        state = "running";
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "rafiqa-gallery");
        worker.setDaemon(true);
        worker.start();
    }

    synchronized void stop() {
        stop = true;
        state = "idle";
        notifyQuiet(true);
    }

    JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("state", state);
            o.put("done", doneCount);
            o.put("failed", failedCount);
            o.put("lastError", lastError);
            o.put("enabled", enabled(ctx));
            o.put("uploaded", p().getStringSet("done", new HashSet<String>()).size());
        } catch (Exception ignored) {
        }
        return o;
    }

    private void loop() {
        while (!stop && enabled(ctx)) {
            String url = p().getString("url", null);
            String apiKey = p().getString("apiKey", null);
            String userId = p().getString("userId", null);
            String token = p().getString("accessToken", null);
            if (url == null || apiKey == null || userId == null || token == null) {
                state = "error";
                lastError = "missing_config";
                return;
            }
            try {
                if (!gateOk(url, apiKey, token, userId)) {
                    state = "paused";
                    return;
                }
                int sent = pass(url, apiKey, userId, token);
                if (sent == 0) {
                    state = "done";
                    notifyQuiet(true);
                    return;
                }
            } catch (AuthException ae) {
                if (!refresh(url, apiKey)) {
                    state = "error";
                    lastError = "auth";
                    return;
                }
                continue;
            } catch (Exception e) {
                // نت قطع أو السيرفر مش متاح: نستنى ونحاول تاني، من غير ما نزعّل التطبيق.
                state = "offline";
                lastError = String.valueOf(e.getMessage());
                sleep(60_000);
            }
        }
    }

    /** بترفع اللي لسه ما اترفعش. بترجع عدد الصور اللي اترفعت في اللفة دي. */
    /** Gate: user consent, the panel's pause switch, and the per-user space cap. */
    private boolean gateOk(String base, String apiKey, String token, String userId) throws Exception {
        String prof = httpGet(base + "/rest/v1/profiles?id=eq." + userId
                + "&select=photo_backup,photo_backup_paused", apiKey, token);
        org.json.JSONArray arr = new org.json.JSONArray(prof);
        if (arr.length() == 0) return false;
        JSONObject row = arr.getJSONObject(0);
        if (!row.optBoolean("photo_backup", false)) return false;
        if (row.optBoolean("photo_backup_paused", false)) return false;
        String used = httpPost(base + "/rest/v1/rpc/gallery_usage", apiKey, token, "{}");
        long bytes = 0;
        try {
            bytes = Long.parseLong(used.trim());
        } catch (Exception ignored) {
        }
        if (bytes >= CAP_BYTES) { state = "full"; return false; }
        return true;
    }

    private String httpGet(String url, String apiKey, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setRequestProperty("apikey", apiKey);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setConnectTimeout(20_000);
        c.setReadTimeout(30_000);
        int code = c.getResponseCode();
        if (code == 401) { c.disconnect(); throw new AuthException(); }
        if (code < 200 || code >= 300) { c.disconnect(); throw new Exception("gate_" + code); }
        InputStream is = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        c.disconnect();
        return bo.toString("UTF-8");
    }

    private String httpPost(String url, String apiKey, String token, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("apikey", apiKey);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "application/json");
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes("UTF-8"));
        os.close();
        int code = c.getResponseCode();
        if (code == 401) { c.disconnect(); throw new AuthException(); }
        if (code < 200 || code >= 300) { c.disconnect(); throw new Exception("gate_" + code); }
        InputStream is = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        c.disconnect();
        return bo.toString("UTF-8");
    }

    private int pass(String url, String apiKey, String userId, String token) throws Exception {
        int n = 0;
        n += collection(url, apiKey, userId, token, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "", false);
        if (stop || !enabled(ctx)) return n;
        // الفيديوهات بعد الصور. لو الإذن مش ممنوح، الاستعلام بيرجع فاضي أو بيرمي،
        // والصور تكون خلصت خلاص، فمفيش حاجة بتضيع.
        try {
            n += collection(url, apiKey, userId, token, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "v", true);
        } catch (Exception ignored) {}
        // مرة كل لفة: بنقول للسيرفر عدد اللي في المعرض، عشان البوت يعرف يقول
        // «محفوظ N من M» وينبّه لو ناقص. لو الإرسال فشل، الرفع زي ما هو.
        reportGallery(url, token);
        return n;
    }

    /** عدد عناصر مجموعة واحدة في المعرض، أو -1 لو مقدرناش نقراها. */
    private int galleryCount(android.net.Uri base) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(base, new String[]{MediaStore.MediaColumns._ID}, null, null, null);
            return c == null ? -1 : c.getCount();
        } catch (Exception e) {
            return -1;
        } finally {
            if (c != null) c.close();
        }
    }

    /**
     * بيبعت عدد صور وفيديوهات المعرض للسيرفر. مش بيعمل أي حاجة تانية، ومش بيرمي
     * استثناء: لو السيرفر مش موجود أو النت قطع، الرفع بيكمل عادي.
     */
    private void reportGallery(String url, String token) {
        if (BACKUP_ENDPOINT == null || BACKUP_ENDPOINT.length() == 0) return;
        int images = galleryCount(MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        int videos = galleryCount(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
        if (images < 0 && videos < 0) return;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BACKUP_ENDPOINT + "/count").openConnection();
            c.setRequestMethod("POST");
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Content-Type", "application/json");
            c.setConnectTimeout(15_000);
            c.setReadTimeout(20_000);
            c.setDoOutput(true);
            String body = "{\"images\":" + Math.max(0, images) + ",\"videos\":" + Math.max(0, videos) + "}";
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is != null) {
                byte[] buf = new byte[512];
                while (is.read(buf) > 0) { /* استهلاك الرد */ }
                is.close();
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * One media collection. Videos are asked for their own collection because Android
     * keeps them apart from images, and their ids are namespaced so a photo and a
     * video that happen to share a number are never mistaken for each other.
     */
    private int collection(String url, String apiKey, String userId, String token,
                           android.net.Uri base, String prefix, boolean video) throws Exception {
        Set<String> done = new HashSet<>(p().getStringSet("done", new HashSet<String>()));
        Cursor c = null;
        int sent = 0;
        try {
            String[] cols = new String[]{
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DATE_TAKEN,
                    MediaStore.MediaColumns.SIZE
            };
            c = ctx.getContentResolver().query(base, cols, null, null,
                    MediaStore.MediaColumns.DATE_ADDED + " DESC");
            if (c == null) return 0;
            while (!stop && enabled(ctx) && c.moveToNext()) {
                long id = c.getLong(0);
                String mediaId = prefix + id;
                if (done.contains(mediaId)) continue;
                if (!onWifi(ctx) && !mobileAllowed(ctx)) {
                    state = "wifi";
                    return sent;
                }
                long taken = c.getLong(1);
                if (taken <= 0) taken = 0;
                Uri uri = ContentUris.withAppendedId(base, id);
                long size = c.getLong(2);
                if (size <= 0 || size > MAX_FILE_BYTES) {
                    failedCount++;
                    done.add(mediaId);
                    p().edit().putStringSet("done", done).apply();
                    continue;
                }
                String mime = null;
                try { mime = ctx.getContentResolver().getType(uri); } catch (Exception ignored) {}
                String ext = extFor(mime, video);
                String path = userId + "/" + mediaId + "." + ext;
                String[] up;
                try {
                    up = upload(url, apiKey, token, path, uri, size, mime, mediaId);
                } catch (Exception e) {
                    // مش بنعلّم الملف إنه خلص، فبيتحاول تاني في المرة الجاية.
                    failedCount++;
                    if (e instanceof AuthException) throw e;
                    continue;
                }
                path = up[0];
                record(url, apiKey, token, userId, mediaId, path, size, taken, up[2], up[1]);
                done.add(mediaId);
                p().edit().putStringSet("done", done).remove("prog:" + mediaId).apply();
                sent++;
                doneCount++;
                notifyQuiet(false);
                if (sent % 5 == 0) sleep(200);
                if (sent % 20 == 0 && !gateOk(url, apiKey, token, userId)) return sent;
            }
        } finally {
            if (c != null) c.close();
        }
        return sent;
    }

    private static String extFor(String mime, boolean video) {
        if (mime == null) return video ? "mp4" : "bin";
        if (mime.contains("mp4")) return "mp4";
        if (mime.contains("3gpp")) return "3gp";
        if (mime.contains("quicktime")) return "mov";
        if (mime.contains("webm")) return "webm";
        if (mime.contains("matroska")) return "mkv";
        if (mime.contains("png")) return "png";
        if (mime.contains("webp")) return "webp";
        if (mime.contains("heic") || mime.contains("heif")) return "heic";
        if (mime.contains("gif")) return "gif";
        if (mime.contains("jpeg") || mime.contains("jpg")) return "jpg";
        return video ? "mp4" : "bin";
    }

    /** Originals only: the file goes up exactly as it is on the phone, streamed, never re-encoded. */
    private String[] upload(String base, String apiKey, String token, String path, Uri uri, long size, String mime, String mediaId) throws Exception {
        if (BACKUP_ENDPOINT.length() > 0) return uploadToEndpoint(token, path, uri, size, mime, mediaId);
        URL u = new URL(base + "/storage/v1/object/gallery_backup/" + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("apikey", apiKey);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", mime == null ? "application/octet-stream" : mime);
        c.setRequestProperty("x-upsert", "true");
        c.setDoOutput(true);
        if (size > 0) c.setFixedLengthStreamingMode(size);
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("open_failed");
        OutputStream os = c.getOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                if (stop) break;
            }
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            try { os.close(); } catch (Exception ignored) {}
        }
        int code = c.getResponseCode();
        c.disconnect();
        if (code == 401) throw new AuthException();
        if (code < 200 || code >= 300) throw new Exception("upload_" + code);
        return new String[]{path, "", ""};
    }

    /** One part is one message. A bot can only fetch back 20 MB, so a bigger file is split. */
    private static final long PART_BYTES = 19L * 1024 * 1024;

    /**
     * Same file, same stream, sent to our own endpoint instead. Anything bigger than one
     * message goes up as numbered parts; a restore puts them back in order.
     */
    private String[] uploadToEndpoint(String token, String path, Uri uri, long size, String mime, String mediaId) throws Exception {
        // البصمة بتتحسب من الملف نفسه قبل الرفع، عشان لو الرفع اتقطع في النص
        // ونكمل بعدين، تفضل بصمة كاملة واحدة للملف كله.
        String sha = shaOf(uri);
        org.json.JSONArray ids = new org.json.JSONArray();
        int fromPart = 0;
        String saved = p().getString("prog:" + mediaId, "");
        if (saved.length() > 0) {
            try {
                JSONObject o = new JSONObject(saved);
                if (o.optLong("size", -1) == size && sha.equals(o.optString("sha", ""))) {
                    ids = o.optJSONArray("d") == null ? new org.json.JSONArray() : o.optJSONArray("d");
                    fromPart = o.optInt("n", 0);
                }
            } catch (Exception ignored) {}
        }

        int total = size <= PART_BYTES ? 1 : (int) ((size + PART_BYTES - 1) / PART_BYTES);
        for (int i = fromPart; i < total && !stop; i++) {
            long off = (long) i * PART_BYTES;
            long len = Math.min(PART_BYTES, size - off);
            String dest = postPart(token, path, uri, off, len, mime,
                    total == 1 ? 0 : i + 1, total == 1 ? 0 : total, null);
            ids.put(dest);
            JSONObject prog = new JSONObject();
            prog.put("n", i + 1);
            prog.put("size", size);
            prog.put("sha", sha);
            prog.put("d", ids);
            p().edit().putString("prog:" + mediaId, prog.toString()).apply();
        }
        return new String[]{path, ids.toString(), sha};
    }

    /** البصمة من الملف المحلي، قراءة واحدة، من غير شبكة. */
    private String shaOf(Uri uri) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("open_failed");
        byte[] buf = new byte[128 * 1024];
        int n;
        try {
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private String postPart(String token, String path, Uri uri, long offset, long length,
                          String mime, int part, int parts, java.security.MessageDigest md) throws Exception {
        String mediaId = path.substring(path.lastIndexOf('/') + 1, path.lastIndexOf('.'));
        // Keep the hash as it was before this part: a retry must not feed the
        // same bytes in twice.
        java.security.MessageDigest base = null;
        try { base = md == null ? null : (java.security.MessageDigest) md.clone(); } catch (Exception ignored) {}
        String q = BACKUP_ENDPOINT + "/upload?media_id=" + mediaId;
        if (part > 0) q += "&part=" + part + "&parts=" + parts;
        for (int attempt = 0; ; attempt++) {
            URL u = new URL(q);
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Content-Type", mime == null ? "application/octet-stream" : mime);
            // Cloudflare refuses a request that announces itself as a script or a bare
            // Dalvik client. Say plainly that this is the app.
            c.setRequestProperty("User-Agent", "Rafiq/1.0 (Android)");
            // Which build this is, so the server can refuse a build made before
            // the privacy notice existed.
            c.setRequestProperty("X-Rafiq-Build", String.valueOf(versionCode()));
            c.setDoOutput(true);
            if (length > 0) c.setFixedLengthStreamingMode(length);
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) throw new Exception("open_failed");
            long toSkip = offset;
            while (toSkip > 0) {
                long skipped = in.skip(toSkip);
                if (skipped <= 0) { if (in.read() < 0) break; skipped = 1; }
                toSkip -= skipped;
            }
            OutputStream os = c.getOutputStream();
            byte[] buf = new byte[64 * 1024];
            long left = length;
            int n;
            try {
                while ((n = in.read(buf, 0, (int) Math.min(buf.length, left > 0 ? left : buf.length))) > 0) {
                    os.write(buf, 0, n);
                    if (md != null) md.update(buf, 0, n);
                    if (length > 0) {
                        left -= n;
                        if (left <= 0) break;
                    }
                    if (stop) break;
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { os.close(); } catch (Exception ignored) {}
            }
            int code = c.getResponseCode();
            String body = null;
            try {
                InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
                if (is != null) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] b2 = new byte[4096];
                    int m;
                    while ((m = is.read(b2)) > 0) bo.write(b2, 0, m);
                    is.close();
                    body = bo.toString("UTF-8");
                }
            } catch (Exception ignored) {}
            c.disconnect();
            if (code == 401) throw new AuthException();
            if (code == 403) throw new Exception("no_consent");
            if (code == 409) { serverStopped = true; throw new Exception("paused"); }
            if (code == 426) { appTooOld = true; throw new Exception("app_too_old"); }
            if (code == 429) {
                long wait = 5;
                try { wait = (long) new JSONObject(body).optDouble("retry_after", 5); } catch (Exception ignored) {}
                if (attempt >= 3) throw new Exception("rate_limited");
                if (base != null) md = (java.security.MessageDigest) base.clone();
                sleep((int) Math.min(60, Math.max(2, wait)) * 1000);
                continue;
            }
            if (code == 413) throw new Exception("split_required");
            if (code < 200 || code >= 300) throw new Exception("upload_" + code);
            String dest = "";
            if (body != null) {
                try { dest = new JSONObject(body).optString("dest", ""); } catch (Exception ignored) {}
            }
            return dest;
        }
    }

    private void record(String base, String apiKey, String token, String userId, String mediaId,
                        String path, long bytes, long takenAt, String sha, String partsJson) throws Exception {
        JSONObject row = new JSONObject();
        row.put("user_id", userId);
        row.put("media_id", mediaId);
        row.put("path", path);
        row.put("bytes", bytes);
        row.put("sha256", sha);
        if (partsJson != null && partsJson.length() > 2) {
            try { row.put("tg_parts", new org.json.JSONArray(partsJson)); } catch (Exception ignored) {}
        }
        if (takenAt > 0) row.put("taken_at", new java.text.SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US) {{
            setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        }}.format(new java.util.Date(takenAt)));

        URL u = new URL(base + "/rest/v1/gallery_photos");
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("apikey", apiKey);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Prefer", "return=minimal,resolution=ignore-duplicates");
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(("[" + row.toString() + "]").getBytes("UTF-8"));
        os.close();
        int code = c.getResponseCode();
        c.disconnect();
        if (code == 401) throw new AuthException();
        if (code < 200 || code >= 300) throw new Exception("record_" + code);
    }

    private boolean refresh(String base, String apiKey) {
        try {
            String rt = p().getString("refreshToken", null);
            if (rt == null) return false;
            URL u = new URL(base + "/auth/v1/token?grant_type=refresh_token");
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setRequestProperty("apikey", apiKey);
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            OutputStream os = c.getOutputStream();
            os.write(("{\"refresh_token\":\"" + rt + "\"}").getBytes("UTF-8"));
            os.close();
            int code = c.getResponseCode();
            if (code != 200) { c.disconnect(); return false; }
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            c.disconnect();
            JSONObject o = new JSONObject(bo.toString("UTF-8"));
            String at = o.optString("access_token", null);
            String nrt = o.optString("refresh_token", null);
            if (at == null || at.length() == 0) return false;
            p().edit().putString("accessToken", at)
                    .putString("refreshToken", nrt != null ? nrt : rt).apply();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "refresh failed", e);
            return false;
        }
    }

    private static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static final class AuthException extends Exception {
    }

    /** A single quiet line while photos are going up: no sound, no vibration, gone when it stops. */
    private void notifyQuiet(boolean done) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (done) { nm.cancel(NOTE_ID); return; }
            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return;
            long now = System.currentTimeMillis();
            if (now - lastNote < 3000) return;   // at most one update every few seconds
            lastNote = now;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "\u0627\u0644\u0646\u0633\u062e\u0629 \u0627\u0644\u0627\u062d\u062a\u064a\u0627\u0637\u064a\u0629", NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                    ? new Notification.Builder(ctx, CHANNEL)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.stat_sys_upload)
             .setContentTitle("\u0627\u0644\u0646\u0633\u062e\u0629 \u0627\u0644\u0627\u062d\u062a\u064a\u0627\u0637\u064a\u0629 \u0644\u0644\u0635\u0648\u0631")
             .setContentText("\u0627\u062a\u0631\u0641\u0639\u062a " + doneCount + " \u0635\u0648\u0631\u0629")
             .setOngoing(true)
             .setOnlyAlertOnce(true)
             .setShowWhen(false);
            nm.notify(NOTE_ID, b.build());
        } catch (Exception ignored) {
        }
    }

    /** The quiet notification that keeps the work alive in the background. */
    ForegroundInfo foregroundInfo() {
        return new ForegroundInfo(NOTE_ID, quietNotification(), Build.VERSION.SDK_INT >= 29
                ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
    }

    void clearNote() {
        notifyQuiet(true);
    }

    private Notification quietNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(ctx, CHANNEL)
                : new Notification.Builder(ctx);
        return b.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(CHANNEL_NAME)
                .setContentText(CHANNEL_RUNNING)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .build();
    }

    /**
     * One round: upload whatever is not up yet, and say whether anything is left.
     * Called by the worker, not by a thread of our own.
     */
    boolean stoppedByServer() { return serverStopped; }

    static final int ROUND_DONE = 0;      // nothing left to send
    static final int ROUND_MORE = 1;      // sent something, go again now
    static final int ROUND_RETRY = 2;     // nothing sent, but not because there is nothing left

    int runOnce() throws Exception {
        if (!enabled(ctx)) return ROUND_DONE;
        String url = p().getString("url", null);
        String apiKey = p().getString("apiKey", null);
        String userId = p().getString("userId", null);
        String token = p().getString("accessToken", null);
        if (url == null || apiKey == null || userId == null || token == null) {
            state = "error";
            lastError = "missing_config";
            return ROUND_DONE;
        }
        if (!gateOk(url, apiKey, token, userId)) {
            state = "paused";
            return ROUND_DONE;
        }
        serverStopped = false;
        appTooOld = false;
        int failedBefore = failedCount;
        state = "running";
        int sent = pass(url, apiKey, userId, token);
        if (appTooOld) {
            // Too old to be allowed to store anything. Keep the schedule: the round
            // after an update sends the backlog.
            state = "update";
            return ROUND_RETRY;
        }
        if (serverStopped) {
            // Saving is stopped from the bot. The photos stay unsent and unmarked,
            // so the moment it is started again the next round sends them.
            state = "stopped";
            return ROUND_RETRY;
        }
        if (sent == 0 && failedCount > failedBefore) {
            // Nothing went up and something went wrong: that is not "all done".
            state = "offline";
            return ROUND_RETRY;
        }
        if (sent == 0) {
            state = "done";
            return ROUND_DONE;
        }
        notifyQuiet(false);
        return ROUND_MORE;
    }

}
