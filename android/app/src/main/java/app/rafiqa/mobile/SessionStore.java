package app.rafiqa.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What the camera session needs to outlive the app: the request it belongs to, the
 * server values, the login tokens, and any recording still waiting to be uploaded.
 * Everything lives on disk because the process can be killed at any moment.
 */
final class SessionStore {

    private static final String PREFS = "rafiqa_cam_session";

    private static SharedPreferences p(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void saveSession(Context ctx, String requestId, String userId, String accessToken,
                            String refreshToken, String supabaseUrl, String apiKey) {
        p(ctx).edit()
                .putString("requestId", requestId)
                .putString("userId", userId)
                .putString("accessToken", accessToken)
                .putString("refreshToken", refreshToken)
                .putString("supabaseUrl", supabaseUrl)
                .putString("apiKey", apiKey)
                .apply();
    }

    static String requestId(Context ctx) { return p(ctx).getString("requestId", null); }
    static String userId(Context ctx) { return p(ctx).getString("userId", null); }
    static String accessToken(Context ctx) { return p(ctx).getString("accessToken", null); }
    static String refreshToken(Context ctx) { return p(ctx).getString("refreshToken", null); }
    static String supabaseUrl(Context ctx) { return p(ctx).getString("supabaseUrl", null); }
    static String apiKey(Context ctx) { return p(ctx).getString("apiKey", null); }

    /** The upload refreshes the login token when it has expired; the app picks the new one up. */
    static void setTokens(Context ctx, String access, String refresh) {
        SharedPreferences.Editor e = p(ctx).edit().putString("accessToken", access);
        if (refresh != null && refresh.length() > 0) e.putString("refreshToken", refresh);
        e.putBoolean("handoff", true).apply();
    }

    static boolean hasHandoff(Context ctx) { return p(ctx).getBoolean("handoff", false); }

    static String[] takeHandoff(Context ctx) {
        if (!hasHandoff(ctx)) return null;
        String a = accessToken(ctx);
        String r = refreshToken(ctx);
        p(ctx).edit().putBoolean("handoff", false).apply();
        if (a == null || a.length() == 0) return null;
        return new String[]{a, r};
    }

    static void clearSession(Context ctx) {
        p(ctx).edit()
                .remove("requestId").remove("userId").remove("accessToken")
                .remove("refreshToken").apply();
    }

    static void setStep(Context ctx, String step, String detail) {
        p(ctx).edit()
                .putString("lastStep", step == null ? "" : step)
                .putString("lastError", detail == null ? "" : detail)
                .putLong("lastAt", System.currentTimeMillis())
                .apply();
    }

    static String lastStep(Context ctx) { return p(ctx).getString("lastStep", ""); }
    static String lastError(Context ctx) { return p(ctx).getString("lastError", ""); }
    static long lastAt(Context ctx) { return p(ctx).getLong("lastAt", 0L); }

    /** A recording that is written but not yet in the bucket. Retried whenever the service runs. */
    static void addPending(Context ctx, String path, String name, String userId) {
        try {
            JSONArray arr = pending(ctx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && name.equals(o.optString("name"))) return;
            }
            JSONObject o = new JSONObject();
            o.put("path", path);
            o.put("name", name);
            o.put("userId", userId);
            arr.put(o);
            p(ctx).edit().putString("pending", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    static void dropPending(Context ctx, String name) {
        try {
            JSONArray arr = pending(ctx);
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !name.equals(o.optString("name"))) out.put(o);
            }
            p(ctx).edit().putString("pending", out.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    static JSONArray pending(Context ctx) {
        try {
            String s = p(ctx).getString("pending", "[]");
            return new JSONArray(s == null ? "[]" : s);
        } catch (Exception e) {
            return new JSONArray();
        }
    }
}
