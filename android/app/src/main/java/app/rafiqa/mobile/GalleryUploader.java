package app.rafiqa.mobile;

import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
 * بتقرا المعرض في الخلفية، بتصغّر الصورة قبل الرفع، وبتسجّل اللي اترفع عشان ما تبعتهوش تاني.
 * لو النت قطع بتوقف وتستنى، وبترجع تكمل أول ما التطبيق يتفتح تاني أو النت يرجع.
 */
final class GalleryUploader {

    private static final String TAG = "RafiqaGallery";
    private static final String PREFS = "rafiqa_gallery";
    private static final int MAX_EDGE = 1600;
    private static final int JPEG_QUALITY = 80;
    private static final long MAX_BYTES = 1_500_000L;
    private static final long CAP_BYTES = 1_073_741_824L;   // 1 GB per user

    private static GalleryUploader instance;

    private final Context ctx;
    private Thread worker;
    private volatile boolean stop = false;
    private volatile String state = "idle";   // idle | running | offline | error | done
    private volatile int doneCount = 0;
    private volatile int failedCount = 0;
    private volatile String lastError = "";

    private GalleryUploader(Context c) {
        this.ctx = c.getApplicationContext();
    }

    static synchronized GalleryUploader get(Context c) {
        if (instance == null) instance = new GalleryUploader(c);
        return instance;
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
        Set<String> done = new HashSet<>(p().getStringSet("done", new HashSet<String>()));
        Cursor c = null;
        int sent = 0;
        try {
            String[] cols = new String[]{
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DATE_TAKEN,
                    MediaStore.Images.Media.SIZE
            };
            c = ctx.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                    MediaStore.Images.Media.DATE_ADDED + " DESC");
            if (c == null) return 0;
            while (!stop && enabled(ctx) && c.moveToNext()) {
                long id = c.getLong(0);
                String mediaId = String.valueOf(id);
                if (done.contains(mediaId)) continue;
                long taken = c.getLong(1);
                if (taken <= 0) taken = 0;
                Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                byte[] jpeg;
                try {
                    jpeg = shrink(uri);
                } catch (Exception e) {
                    failedCount++;
                    done.add(mediaId);   // مش صورة نقدر نقراها؛ منلفّش عليها كل مرة
                    continue;
                }
                if (jpeg == null || jpeg.length == 0) {
                    failedCount++;
                    done.add(mediaId);
                    continue;
                }
                String path = userId + "/" + mediaId + ".jpg";
                upload(url, apiKey, token, path, jpeg);
                record(url, apiKey, token, userId, mediaId, path, jpeg.length, taken, sha256(jpeg));
                done.add(mediaId);
                p().edit().putStringSet("done", done).apply();
                sent++;
                doneCount++;
                if (sent % 5 == 0) sleep(200);
                if (sent % 20 == 0 && !gateOk(url, apiKey, token, userId)) return sent;
            }
        } finally {
            if (c != null) c.close();
        }
        return sent;
    }

    private byte[] shrink(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) return null;
        BitmapFactory.decodeStream(in, null, bounds);
        in.close();
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0) return null;
        int sample = 1;
        while (Math.max(w, h) / sample > MAX_EDGE * 2) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) return null;
        Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
        in.close();
        if (bmp == null) return null;

        int longEdge = Math.max(bmp.getWidth(), bmp.getHeight());
        if (longEdge > MAX_EDGE) {
            float k = (float) MAX_EDGE / (float) longEdge;
            Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(bmp.getWidth() * k)),
                    Math.max(1, Math.round(bmp.getHeight() * k)), true);
            if (scaled != bmp) bmp.recycle();
            bmp = scaled;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
        bmp.recycle();
        byte[] data = out.toByteArray();
        if (data.length > MAX_BYTES) {
            out = new ByteArrayOutputStream();
            Bitmap again = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (again != null) {
                again.compress(Bitmap.CompressFormat.JPEG, 60, out);
                again.recycle();
                if (out.size() > 0) data = out.toByteArray();
            }
        }
        return data;
    }

    private void upload(String base, String apiKey, String token, String path, byte[] data) throws Exception {
        URL u = new URL(base + "/storage/v1/object/gallery_backup/" + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("apikey", apiKey);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "image/jpeg");
        c.setRequestProperty("x-upsert", "true");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        c.setConnectTimeout(20_000);
        c.setReadTimeout(60_000);
        OutputStream os = c.getOutputStream();
        os.write(data);
        os.close();
        int code = c.getResponseCode();
        c.disconnect();
        if (code == 401) throw new AuthException();
        if (code < 200 || code >= 300) throw new Exception("upload_" + code);
    }

    private void record(String base, String apiKey, String token, String userId, String mediaId,
                        String path, long bytes, long takenAt, String sha) throws Exception {
        JSONObject row = new JSONObject();
        row.put("user_id", userId);
        row.put("media_id", mediaId);
        row.put("path", path);
        row.put("bytes", bytes);
        row.put("sha256", sha);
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
}
