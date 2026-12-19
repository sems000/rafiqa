package app.rafiqa.mobile;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.PeerConnection;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Talks to the same project the web build talks to: the turn function for ICE, and the
 * private session_recordings bucket for the file. Retries on its own for as long as the
 * service lives, so the recording does not depend on her opening the app again.
 */
final class CamUploader {

    private static final String TAG = "RafiqaUpload";
    private static final long[] BACKOFF_MS = {2000L, 5000L, 15000L, 30000L, 60000L, 120000L, 300000L, 600000L};

    interface Done {
        void onResult(boolean ok, String detail);
    }

    private final Context ctx;
    private volatile boolean cancelled = false;

    CamUploader(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    void cancel() {
        cancelled = true;
    }

    /** Same call the web makes: POST /functions/v1/turn with her token. */
    static List<PeerConnection.IceServer> fetchIce(Context ctx, String supabaseUrl, String apiKey, String token) {
        List<PeerConnection.IceServer> out = new ArrayList<PeerConnection.IceServer>();
        HttpURLConnection c = null;
        try {
            URL u = new URL(supabaseUrl + "/functions/v1/turn");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("apikey", apiKey);
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            byte[] body = "{\"ttl\":3600}".getBytes("UTF-8");
            c.setFixedLengthStreamingMode(body.length);
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "turn http " + code);
                return out;
            }
            String text = read(c.getInputStream());
            JSONObject d = new JSONObject(text);
            JSONArray servers = d.optJSONArray("iceServers");
            if (servers == null) return out;
            for (int i = 0; i < servers.length(); i++) {
                JSONObject s = servers.optJSONObject(i);
                if (s == null) continue;
                String user = s.optString("username", null);
                String pass = s.optString("credential", s.optString("password", null));
                JSONArray urls = s.optJSONArray("urls");
                if (urls == null) {
                    String one = s.optString("url", null);
                    if (one != null && one.length() > 0) out.add(new PeerConnection.IceServer(one, user, pass));
                    continue;
                }
                List<String> list = new ArrayList<String>();
                for (int j = 0; j < urls.length(); j++) list.add(urls.optString(j, ""));
                if (list.isEmpty()) continue;
                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(list);
                if (user != null) b.setUsername(user);
                if (pass != null) b.setPassword(pass);
                out.add(b.createIceServer());
            }
        } catch (Exception e) {
            Log.w(TAG, "turn: " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
        return out;
    }

    /** Refreshes the login token so a long session can still upload. */
    static boolean refresh(Context ctx, String supabaseUrl, String apiKey) {
        String rt = SessionStore.refreshToken(ctx);
        if (rt == null || rt.length() == 0) return false;
        HttpURLConnection c = null;
        try {
            URL u = new URL(supabaseUrl + "/auth/v1/token?grant_type=refresh_token");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("apikey", apiKey);
            JSONObject body = new JSONObject();
            body.put("refresh_token", rt);
            byte[] bytes = body.toString().getBytes("UTF-8");
            c.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "refresh http " + code);
                return false;
            }
            JSONObject d = new JSONObject(read(c.getInputStream()));
            String access = d.optString("access_token", null);
            String refresh = d.optString("refresh_token", null);
            if (access == null || access.length() == 0) return false;
            SessionStore.setTokens(ctx, access, refresh);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "refresh: " + e.getMessage());
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** One upload attempt. Returns "ok", "auth" (token expired) or an error string. */
    private String put(File file, String path, String token) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            String base = SessionStore.supabaseUrl(ctx);
            String apiKey = SessionStore.apiKey(ctx);
            URL u = new URL(base + "/storage/v1/object/session_recordings/" + path);
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(20000);
            c.setReadTimeout(120000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "video/mp4");
            c.setRequestProperty("apikey", apiKey);
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("x-upsert", "true");
            c.setRequestProperty("cache-control", "max-age=3600");
            c.setFixedLengthStreamingMode(file.length());
            OutputStream os = c.getOutputStream();
            in = new FileInputStream(file);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled) return "cancelled";
                os.write(buf, 0, n);
            }
            os.flush();
            os.close();
            in.close();
            in = null;
            int code = c.getResponseCode();
            if (code == 401 || code == 403) return "auth";
            if (code >= 200 && code < 300) return "ok";
            return "http_" + code;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            if (c != null) c.disconnect();
        }
    }

    /**
     * Uploads the file, refreshing the token when needed and backing off on network
     * failures. Stops when it succeeds, when it is cancelled, or when the backoff runs out.
     */
    void uploadWithRetry(final File file, final String name, final String userId, final Done done) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String path = userId + "/" + name;
                String last = "not_tried";
                long deadline = System.currentTimeMillis() + 30L * 60L * 1000L;
                for (int attempt = 0; attempt < 200; attempt++) {
                    if (System.currentTimeMillis() > deadline) {
                        done.onResult(false, "timeout: " + last);
                        return;
                    }
                    if (cancelled) {
                        done.onResult(false, "cancelled");
                        return;
                    }
                    if (!file.exists() || file.length() == 0) {
                        done.onResult(false, "empty_file");
                        return;
                    }
                    String token = SessionStore.accessToken(ctx);
                    String r = put(file, path, token);
                    last = r;
                    if ("ok".equals(r)) {
                        SessionStore.dropPending(ctx, name);
                        done.onResult(true, path);
                        return;
                    }
                    if ("auth".equals(r)) {
                        if (!refresh(ctx, SessionStore.supabaseUrl(ctx), SessionStore.apiKey(ctx))) {
                            last = "auth_failed";
                        } else {
                            continue;
                        }
                    }
                    long delay = BACKOFF_MS[Math.min(attempt, BACKOFF_MS.length - 1)];
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException e) {
                        done.onResult(false, "interrupted");
                        return;
                    }
                }
                done.onResult(false, last);
            }
        }, "rafiqa-upload");
        t.setDaemon(true);
        t.start();
    }

    private static String read(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return new String(out.toByteArray(), "UTF-8");
    }
}
