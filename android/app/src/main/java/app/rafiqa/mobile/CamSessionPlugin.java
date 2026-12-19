package app.rafiqa.mobile;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Starts and stops the camera foreground service from her tap inside the app.
 * The service is the only thing that keeps the session alive when she leaves the app;
 * it must be started while the app is in the foreground (Android 14 rule).
 */
@CapacitorPlugin(name = "CamSession")
public class CamSessionPlugin extends Plugin {

    @PluginMethod
    public void start(PluginCall call) {
        Context ctx = getContext();
        Long startedAt = call.getLong("startedAt");
        Intent i = new Intent(ctx, CamSessionService.class);
        i.putExtra("startedAt", startedAt == null ? System.currentTimeMillis() : startedAt.longValue());
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            call.reject("cam_service_start_failed: " + e.getMessage());
            return;
        }
        JSObject ret = new JSObject();
        ret.put("running", CamSessionService.isRunning());
        call.resolve(ret);
    }

    @PluginMethod
    public void stop(PluginCall call) {
        Context ctx = getContext();
        try {
            ctx.stopService(new Intent(ctx, CamSessionService.class));
        } catch (Exception e) {
            // nothing to stop
        }
        JSObject ret = new JSObject();
        ret.put("running", CamSessionService.isRunning());
        call.resolve(ret);
    }

    @PluginMethod
    public void running(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("running", CamSessionService.isRunning());
        call.resolve(ret);
    }
}
