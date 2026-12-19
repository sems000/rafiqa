package app.rafiqa.mobile;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * The page's only contact with the session. It hands over the request, the project and
 * the login tokens, then the service owns everything: camera, stream, recording.
 */
@CapacitorPlugin(name = "CamSession")
public class CamSessionPlugin extends Plugin {

    private static final String TAG = "RafiqaPlugin";

    @Override
    public void load() {
        CamSessionService.setEndListener(new CamSessionService.EndListener() {
            @Override
            public void onSessionEnded(final String reason) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            JSObject o = new JSObject();
                            o.put("reason", reason);
                            notifyListeners("ended", o);
                        } catch (Exception ignored) {
                        }
                    }
                });
            }
        });
    }

    @PluginMethod
    public void start(PluginCall call) {
        Context ctx = getContext();
        String requestId = call.getString("requestId");
        String userId = call.getString("userId");
        String accessToken = call.getString("accessToken");
        String refreshToken = call.getString("refreshToken");
        String supabaseUrl = call.getString("supabaseUrl");
        String apiKey = call.getString("apiKey");
        Long startedAt = call.getLong("startedAt");

        if (requestId == null || userId == null || supabaseUrl == null || apiKey == null) {
            call.reject("cam_missing_args");
            return;
        }

        Intent i = new Intent(ctx, CamSessionService.class);
        i.putExtra("requestId", requestId);
        i.putExtra("userId", userId);
        i.putExtra("accessToken", accessToken);
        i.putExtra("refreshToken", refreshToken);
        i.putExtra("supabaseUrl", supabaseUrl);
        i.putExtra("apiKey", apiKey);
        i.putExtra("startedAt", startedAt == null ? System.currentTimeMillis() : startedAt.longValue());
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            Log.w(TAG, "start: " + e.getMessage());
            call.reject("cam_service_start_failed: " + e.getMessage());
            return;
        }
        // The service promotes itself asynchronously; answer with what actually happened,
        // so the page can show the real reason instead of guessing.
        final PluginCall pending = call;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                JSObject ret = new JSObject();
                ret.put("running", CamSessionService.isRunning());
                ret.put("step", SessionStore.lastStep(getContext()));
                ret.put("error", SessionStore.lastError(getContext()));
                pending.resolve(ret);
            }
        }, 2000L);
    }

    /** Ends the session the graceful way: the recording is finalized and uploaded. */
    @PluginMethod
    public void stop(PluginCall call) {
        Context ctx = getContext();
        if (!CamSessionService.isRunning()) {
            JSObject done = new JSObject();
            done.put("running", false);
            call.resolve(done);
            return;
        }
        try {
            Intent i = new Intent(ctx, CamSessionService.class);
            i.setAction(CamSessionService.ACTION_END);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            Log.w(TAG, "stop: " + e.getMessage());
        }
        JSObject ret = new JSObject();
        ret.put("running", CamSessionService.isRunning());
        call.resolve(ret);
    }

    @PluginMethod
    public void running(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("running", CamSessionService.isRunning());
        ret.put("startedAt", CamSessionService.getStartedAt());
        call.resolve(ret);
    }

    /**
     * The notification is posted because Android requires one, but on a channel with
     * importance NONE, so it is never shown. Reported as disabled so the page never
     * gates the session on a visible notification.
     */
    @PluginMethod
    public void notifyEnabled(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("enabled", false);
        ret.put("hidden", true);
        call.resolve(ret);
    }

    /** Everything the app needs to explain a failure, on screen or in a report. */
    @PluginMethod
    public void diag(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("running", CamSessionService.isRunning());
        ret.put("step", SessionStore.lastStep(getContext()));
        ret.put("error", SessionStore.lastError(getContext()));
        ret.put("at", SessionStore.lastAt(getContext()));
        ret.put("pending", SessionStore.pending(getContext()).length());
        ret.put("camera", getContext().checkSelfPermission(android.Manifest.permission.CAMERA)
                == android.content.pm.PackageManager.PERMISSION_GRANTED);
        ret.put("mic", getContext().checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED);
        call.resolve(ret);
    }

    /** If the upload refreshed the login token while the app was closed, hand it back. */
    @PluginMethod
    public void consumeSession(PluginCall call) {
        String[] t = SessionStore.takeHandoff(getContext());
        JSObject ret = new JSObject();
        if (t != null) {
            ret.put("access", t[0]);
            ret.put("refresh", t[1]);
        }
        ret.put("pending", SessionStore.pending(getContext()).length());
        call.resolve(ret);
    }
}
