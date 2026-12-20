package app.rafiqa.mobile;

import android.os.PowerManager;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.net.Uri;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * النسخة الاحتياطية للصور من ناحية الصفحة: تشغيل، إيقاف مؤقت، متابعة، والحالة.
 * الصفحة بتبعت بيانات الدخول والسيرفر، والباقي بيحصل في الخلفية.
 */
@CapacitorPlugin(name = "GalleryBackup")
public class GalleryBackupPlugin extends Plugin {

    @PluginMethod
    public void start(PluginCall call) {
        String url = call.getString("supabaseUrl");
        String apiKey = call.getString("apiKey");
        String userId = call.getString("userId");
        String accessToken = call.getString("accessToken");
        String refreshToken = call.getString("refreshToken");
        if (url == null || apiKey == null || userId == null || accessToken == null) {
            call.reject("backup_missing_args");
            return;
        }
        GalleryUploader.saveConfig(getContext(), url, apiKey, userId, accessToken, refreshToken, true);
        enqueue();
        resolveStatus(call);
    }

    @PluginMethod
    public void pause(PluginCall call) {
        GalleryUploader.setEnabled(getContext(), false);
        WorkManager.getInstance(getContext()).cancelUniqueWork("gallery");
        GalleryUploader.get(getContext()).clearNote();
        resolveStatus(call);
    }

    @PluginMethod
    public void resume(PluginCall call) {
        GalleryUploader.setEnabled(getContext(), true);
        enqueue();
        resolveStatus(call);
    }

    /** استعادة ملف واحد: الصفحة بتبعت بيانات الدخول ومكان الملف، والباقي في الخلفية. */
    @PluginMethod
    public void restore(final PluginCall call) {
        final String token = call.getString("accessToken");
        final String mediaId = call.getString("mediaId");
        final String path = call.getString("path");
        final String sha = call.getString("sha");
        if (token == null || mediaId == null) {
            call.reject("restore_missing_args");
            return;
        }
        final android.content.Context ctx = getContext();
        new Thread(new Runnable() {
            public void run() {
                try {
                    final String saved = GalleryRestore.restore(ctx, token, mediaId, path, sha);
                    getBridge().executeOnMainThread(new Runnable() {
                        public void run() {
                            JSObject o = new JSObject();
                            o.put("ok", true);
                            o.put("path", saved);
                            call.resolve(o);
                        }
                    });
                } catch (final Exception e) {
                    getBridge().executeOnMainThread(new Runnable() {
                        public void run() { call.reject(e.getMessage() == null ? "restore_failed" : e.getMessage()); }
                    });
                }
            }
        }).start();
    }

    /** هل يسمح بالرفع على بيانات الموبايل. الافتراضي: واي فاي بس. */
    @PluginMethod
    public void mobile(PluginCall call) {
        Boolean allow = call.getBoolean("allow");
        GalleryUploader.setMobileAllowed(getContext(), allow != null && allow);
        resolveStatus(call);
    }

    @PluginMethod
    public void status(PluginCall call) {
        resolveStatus(call);
    }

    private void resolveStatus(PluginCall call) {
        try {
            call.resolve(new JSObject(GalleryUploader.get(getContext()).status().toString()));
        } catch (Exception e) {
            call.reject("status_failed");
        }
    }

    /**
     * The work goes to WorkManager, not to a thread. A thread dies with the
     * process the moment the phone needs the memory; this does not.
     */
    private void enqueue() {
        Constraints c = new Constraints.Builder()
                .setRequiredNetworkType(GalleryUploader.mobileAllowed(getContext())
                        ? NetworkType.CONNECTED : NetworkType.UNMETERED)
                .build();
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(GalleryWorker.class)
                .setConstraints(c)
                // A round that ends with saving stopped, or with the network down,
                // asks to be tried again; this is how long it waits before it does.
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(getContext())
                .enqueueUniqueWork("gallery", ExistingWorkPolicy.KEEP, req);
        // And a standing round every few hours, so new photos go up even when the
        // app is never opened.
        PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(GalleryWorker.class, 6, TimeUnit.HOURS)
                .setConstraints(c)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(getContext())
                .enqueueUniquePeriodicWork("gallery-periodic", ExistingPeriodicWorkPolicy.KEEP, periodic);
    }

    /** Whether the system lets the app keep working in the background. */
    @PluginMethod
    public void battery(PluginCall call) {
        boolean exempt = true;
        try {
            PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
            exempt = pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName());
        } catch (Exception ignored) {}
        JSObject o = new JSObject();
        o.put("exempt", exempt);
        call.resolve(o);
    }

    /** Opens the system screen where the user allows background work. */
    @PluginMethod
    public void batterySettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getContext().getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve(new JSObject());
        } catch (Exception e) {
            try {
                Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
                call.resolve(new JSObject());
            } catch (Exception e2) {
                call.reject("no_settings");
            }
        }
    }

}
