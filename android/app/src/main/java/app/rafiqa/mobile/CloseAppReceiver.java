package app.rafiqa.mobile;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/**
 * The notification action says "Close the app", so it closes the app.
 * Closing the app is also what ends the session, so the session is ended first:
 * the page runs its own end sequence (bye to the panel, camera released), then the app goes away.
 */
public class CloseAppReceiver extends BroadcastReceiver {

    public static final String ACTION_CLOSE = "app.rafiqa.mobile.CLOSE_FROM_NOTIFICATION";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        final Context app = ctx.getApplicationContext();
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(CamSessionService.NOTIF_ID);
        } catch (Exception e) {
            // ignore
        }
        try {
            app.stopService(new Intent(app, CamSessionService.class));
        } catch (Exception e) {
            // ignore
        }

        final MainActivity act = MainActivity.current();
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (act.getBridge() != null && act.getBridge().getWebView() != null) {
                            act.getBridge().getWebView().evaluateJavascript(
                                    "try{ if(typeof endCamSession==='function') endCamSession(); }catch(e){}", null);
                        }
                    } catch (Exception e) {
                        // the page may already be gone
                    }
                }
            });
        }

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                Activity a = MainActivity.current();
                if (a != null) {
                    try {
                        a.finishAndRemoveTask();
                    } catch (Exception e) {
                        try { a.finishAffinity(); } catch (Exception e2) { }
                    }
                }
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        android.os.Process.killProcess(android.os.Process.myPid());
                    }
                }, 500);
            }
        }, 600);
    }
}
