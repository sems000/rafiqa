package app.rafiqa.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.text.DateFormat;
import java.util.Date;

/**
 * Keeps the camera session alive while she is elsewhere on the phone.
 * The notification is the one visible sign of the session on her own device:
 * it says the session is live, since when, and carries the action that closes the app.
 * No time cap. The session ends when she taps end or closes the app.
 */
public class CamSessionService extends Service {

    public static final String CHANNEL_ID = "rafiqa_cam_session";
    public static final int NOTIF_ID = 4201;

    private static volatile boolean running = false;
    private static volatile long startedAt = 0L;

    public static boolean isRunning() {
        return running;
    }

    public static long getStartedAt() {
        return startedAt;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Keep the first start time: a second start call (after the camera permission is granted)
        // must not restart the clock on a session that is already live.
        if (!running && intent != null && intent.hasExtra("startedAt")) {
            startedAt = intent.getLongExtra("startedAt", System.currentTimeMillis());
        }
        if (startedAt <= 0L) startedAt = System.currentTimeMillis();
        createChannel(this);
        Notification n = buildNotification(this, startedAt);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // Camera permission missing or the start came from the background: no session without the notification.
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiping the app away is closing it, and closing it ends the session.
        running = false;
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception e) {
            // ignore
        }
        super.onDestroy();
    }

    private static void createChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
        if (ch == null) {
            ch = new NotificationChannel(CHANNEL_ID,
                    ctx.getString(R.string.cam_channel_name), NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(ctx.getString(R.string.cam_channel_desc));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private static Notification buildNotification(Context ctx, long startedAtMs) {
        DateFormat tf = DateFormat.getTimeInstance(DateFormat.SHORT);
        String since = tf.format(new Date(startedAtMs));
        String text = ctx.getString(R.string.cam_notif_text, since);

        Intent closeIntent = new Intent(ctx, CloseAppReceiver.class);
        closeIntent.setAction(CloseAppReceiver.ACTION_CLOSE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 4202, closeIntent, flags);

        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int oflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) oflags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(ctx, 4203, open, oflags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(ctx, CHANNEL_ID);
        } else {
            b = new Notification.Builder(ctx);
        }
        b.setSmallIcon(R.drawable.ic_cam_session)
                .setContentTitle(ctx.getString(R.string.cam_notif_title))
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, ctx.getString(R.string.cam_notif_action), pi).build());
        return b.build();
    }
}
