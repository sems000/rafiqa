package app.rafiqa.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONObject;
import org.webrtc.PeerConnection;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the camera session alive after she closes the app.
 *
 * Nothing of the session runs in the WebView any more: the camera, the WebRTC publisher
 * and the recording all live here, in a foreground service of type camera|microphone.
 * The notification is posted because Android refuses a foreground service without one,
 * but its channel has importance NONE, so it never appears in the shade.
 */
public class CamSessionService extends Service {

    private static final String TAG = "RafiqaSession";

    static final String ACTION_END = "app.rafiqa.mobile.CAM_END";
    static final String CHANNEL_ID = "rafiqa_cam_session";
    static final int NOTIF_ID = 4201;

    private static volatile boolean running = false;
    private static volatile long startedAt = 0L;
    private static volatile String requestId = null;
    private static volatile EndListener endListener = null;

    interface EndListener {
        void onSessionEnded(String reason);
    }

    static void setEndListener(EndListener l) {
        endListener = l;
    }

    static boolean isRunning() {
        return running;
    }

    static long getStartedAt() {
        return startedAt;
    }

    private HandlerThread worker;
    private Handler workerHandler;

    private CamRealtime realtime;
    private CamPublisher publisher;
    private CamCamera camera;
    private CamUploader uploader;

    private String sessionUserId;
    private boolean cameraReady = false;
    private boolean ending = false;
    private PowerManager.WakeLock wakeLock;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        worker = new HandlerThread("rafiqa-session");
        worker.start();
        workerHandler = new Handler(worker.getLooper());
        uploader = new CamUploader(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_END.equals(intent.getAction())) {
            if (!running) {
                stopSelf();
                return START_NOT_STICKY;
            }
            // The service was started again to carry this command; satisfy the foreground
            // requirement of that start before the (possibly long) upload keeps it alive.
            promoteToForeground();
            finish("app_stop");
            return START_NOT_STICKY;
        }
        if (intent != null) {
            String req = intent.getStringExtra("requestId");
            String user = intent.getStringExtra("userId");
            String access = intent.getStringExtra("accessToken");
            String refresh = intent.getStringExtra("refreshToken");
            String url = intent.getStringExtra("supabaseUrl");
            String key = intent.getStringExtra("apiKey");
            long since = intent.getLongExtra("startedAt", System.currentTimeMillis());
            if (req != null && user != null && url != null && key != null) {
                SessionStore.saveSession(this, req, user, access, refresh, url, key);
                requestId = req;
                sessionUserId = user;
                if (!running) startedAt = since;
            }
        }
        if (requestId == null) requestId = SessionStore.requestId(this);
        if (sessionUserId == null) sessionUserId = SessionStore.userId(this);
        if (startedAt <= 0L) startedAt = System.currentTimeMillis();

        if (!promoteToForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!running) {
            running = true;
            acquireWakeLock();
            startSession();
        }
        flushPendingUploads();
        return START_NOT_STICKY;
    }

    /**
     * Android requires a notification for every foreground service. A channel with
     * importance NONE means the notification is never shown: nothing in the shade,
     * no heads-up. The system's own camera indicator and its "active apps" entry
     * cannot be suppressed from inside an app.
     */
    private boolean promoteToForeground() {
        try {
            createChannel();
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                // The microphone type needs RECORD_AUDIO; without it the session still runs,
                // video only, instead of failing outright.
                if (micAllowed()) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                startForeground(NOTIF_ID, n, type);
            } else {
                startForeground(NOTIF_ID, n);
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "foreground refused: " + e.getMessage());
            SessionStore.setStep(this, "foreground", String.valueOf(e.getMessage()));
            running = false;
            return false;
        }
    }

    private boolean micAllowed() {
        try {
            return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
        if (ch == null) {
            ch = new NotificationChannel(CHANNEL_ID, "Rafiqa", NotificationManager.IMPORTANCE_NONE);
            ch.setDescription("Camera session");
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(ch);
        } else if (ch.getImportance() != NotificationManager.IMPORTANCE_NONE) {
            ch.setImportance(NotificationManager.IMPORTANCE_NONE);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_cam_session)
                .setContentTitle("Rafiqa")
                .setContentText("Camera session")
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setPriority(Notification.PRIORITY_MIN);
        return b.build();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rafiqa:camsession");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(6L * 60L * 60L * 1000L);
        } catch (Exception ignored) {
        }
    }

    private void startSession() {
        workerHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    beginSession();
                } catch (Exception e) {
                    Log.w(TAG, "begin: " + e.getMessage());
                    finish("start_failed");
                }
            }
        });
    }

    private void beginSession() {
        if (ending) return;
        String url = SessionStore.supabaseUrl(this);
        String key = SessionStore.apiKey(this);
        String token = SessionStore.accessToken(this);
        String req = requestId;
        sessionUserId = SessionStore.userId(this);
        if (url == null || key == null || req == null || sessionUserId == null) {
            SessionStore.setStep(this, "session_args", "request/user/url/key missing");
            finish("missing_session");
            return;
        }

        final File dir = new File(getFilesDir(), "recordings");
        if (!dir.exists()) dir.mkdirs();

        List<PeerConnection.IceServer> ice = CamUploader.fetchIce(this, url, key, token);
        if (ice.isEmpty()) {
            SessionStore.setStep(this, "turn_fallback", "turn function returned no ice servers");
            ice = new ArrayList<PeerConnection.IceServer>();
            ice.add(new PeerConnection.IceServer("stun:stun.cloudflare.com:3478"));
            ice.add(new PeerConnection.IceServer("stun:stun.cloudflare.com:443"));
        }

        final boolean withAudio = micAllowed();
        publisher = new CamPublisher(this, ice, withAudio, new CamPublisher.Listener() {
            @Override
            public void onLocalOffer(final String sdp) {
                sendOffer(sdp);
            }

            @Override
            public void onLocalIce(JSONObject candidate) {
                try {
                    JSONObject p = new JSONObject();
                    p.put("c", candidate);
                    p.put("from", "pub");
                    if (realtime != null) realtime.send("ice", p);
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onState(String state) {
                Log.i(TAG, "rtc: " + state);
            }
        });
        publisher.prepare();

        SurfaceTexture texture = publisher.surfaceTexture();
        if (texture == null) {
            SessionStore.setStep(this, "capture", "no surface texture");
            finish("no_texture");
            return;
        }

        camera = new CamCamera(this, texture, dir, req, withAudio, new CamCamera.Listener() {
            @Override
            public void onReady(int width, int height, int rotationDegrees) {
                if (ending) return;
                SessionStore.setStep(CamSessionService.this, "live", "camera " + width + "x" + height);
                cameraReady = true;
                if (publisher != null) publisher.startCapture(width, height, rotationDegrees);
                // The panel asks for an offer by sending "join"; offer once on our own too,
                // so a viewer that was already waiting gets it immediately.
                if (publisher != null) publisher.offer();
            }

            @Override
            public void onLensChanged(boolean back, int rotationDegrees, long gapMs) {
                if (publisher != null) publisher.setRotation(rotationDegrees);
                SessionStore.setStep(CamSessionService.this, "lens", (back ? "back" : "front") + " gap " + gapMs + "ms");
                try {
                    JSONObject p = new JSONObject();
                    p.put("facing", back ? "back" : "front");
                    p.put("gap_ms", gapMs);
                    if (realtime != null) realtime.send("lens_done", p);
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onSegment(File file, long startedAtMs) {
                uploadSegment(file, startedAtMs);
            }

            @Override
            public void onLensUnavailable(String reason) {
                SessionStore.setStep(CamSessionService.this, "lens_unavailable", String.valueOf(reason));
                try {
                    JSONObject p = new JSONObject();
                    p.put("reason", reason == null ? "" : reason);
                    if (realtime != null) realtime.send("lens_unavailable", p);
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "camera error: " + message);
                SessionStore.setStep(CamSessionService.this, "camera", message);
                finish("camera_failed");
            }
        });
        if (ending) return;
        camera.start();

        realtime = new CamRealtime(url, key, req, new CamRealtime.Listener() {
            @Override
            public void onJoined() {
                SessionStore.setStep(CamSessionService.this, "signal_joined", "");
                if (cameraReady && publisher != null) publisher.offer();
            }

            @Override
            public void onBroadcast(String event, JSONObject payload) {
                handleBroadcast(event, payload);
            }

            @Override
            public void onGone(String reason) {
                Log.i(TAG, "signalling gone: " + reason);
                SessionStore.setStep(CamSessionService.this, "signal_gone", String.valueOf(reason));
            }
        });
        realtime.connect();
        // If the room never opens, say so instead of hanging in "connecting".
        workerHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (ending) return;
                String step = SessionStore.lastStep(CamSessionService.this);
                if (!"signal_joined".equals(step) && !"live".equals(step)) {
                    SessionStore.setStep(CamSessionService.this, "signal_timeout", "room did not open in 10s");
                }
            }
        }, 10000L);
    }

    private void handleBroadcast(String event, JSONObject payload) {
        try {
            if ("join".equals(event)) {
                if (publisher != null) publisher.offer();
                return;
            }
            if ("answer".equals(event)) {
                JSONObject sdp = payload.optJSONObject("sdp");
                if (sdp != null && publisher != null) publisher.acceptAnswer(sdp.optString("sdp", null));
                return;
            }
            if ("ice".equals(event)) {
                JSONObject c = payload.optJSONObject("c");
                if (c != null && publisher != null) publisher.addRemoteIce(c);
                return;
            }
            if ("lens".equals(event)) {
                String facing = payload == null ? "" : payload.optString("facing", "");
                boolean back = "back".equals(facing);
                if (camera != null && cameraReady) camera.switchLens(back);
                else if (realtime != null) {
                    JSONObject p = new JSONObject();
                    p.put("reason", "no_session");
                    realtime.send("lens_unavailable", p);
                }
                return;
            }
            if ("end".equals(event)) {
                finish("admin_end");
            }
        } catch (Exception e) {
            Log.w(TAG, "broadcast: " + e.getMessage());
        }
    }

    private void sendOffer(final String sdp) {
        if (realtime == null) return;
        try {
            JSONObject s = new JSONObject();
            s.put("type", "offer");
            s.put("sdp", sdp);
            JSONObject p = new JSONObject();
            p.put("sdp", s);
            realtime.send("offer", p);
        } catch (Exception ignored) {
        }
    }

    private void flushPendingUploads() {
        workerHandler.post(new Runnable() {
            @Override
            public void run() {
                org.json.JSONArray arr = SessionStore.pending(CamSessionService.this);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String name = o.optString("name", "");
                    String path = o.optString("path", "");
                    String user = o.optString("userId", "");
                    if (name.length() == 0 || path.length() == 0) continue;
                    File f = new File(path);
                    if (!f.exists()) {
                        SessionStore.dropPending(CamSessionService.this, name);
                        continue;
                    }
                    CamUploader u = new CamUploader(CamSessionService.this);
                    u.uploadWithRetry(f, name, user, new CamUploader.Done() {
                        @Override
                        public void onResult(boolean ok, String detail) {
                            Log.i(TAG, "pending upload " + (ok ? "ok " : "failed ") + detail);
                        }
                    });
                }
            }
        });
    }

    /** Ends the session once: stops capture, finalizes the file, uploads it, stops the service. */
    private void finish(final String reason) {
        if (ending) return;
        ending = true;
        running = false;
        workerHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (realtime != null) {
                        JSONObject empty = new JSONObject();
                        realtime.send("bye", empty);
                    }
                } catch (Exception ignored) {
                }
                try {
                    if (camera != null) camera.stop();
                } catch (Exception ignored) {
                }
                try {
                    if (publisher != null) publisher.stop();
                } catch (Exception ignored) {
                }
                try {
                    if (realtime != null) realtime.close();
                } catch (Exception ignored) {
                }

                final File last = camera != null ? camera.currentFile() : null;
                final long lastStart = camera != null ? camera.currentStartMs() : 0L;
                if (last != null && last.exists() && last.length() > 0) {
                    final String name = segmentName(lastStart);
                    if (name != null && sessionUserId != null) {
                        SessionStore.addPending(CamSessionService.this, last.getAbsolutePath(), name, sessionUserId);
                        uploader.uploadWithRetry(last, name, sessionUserId, new CamUploader.Done() {
                            @Override
                            public void onResult(boolean ok, String detail) {
                                Log.i(TAG, "upload " + (ok ? "ok " : "failed ") + detail);
                                if (ok) {
                                    try {
                                        last.delete();
                                    } catch (Exception ignored) {
                                    }
                                }
                                notifyEnded(reason);
                                stopSelf();
                            }
                        });
                        return;
                    }
                }
                notifyEnded(reason);
                stopSelf();
            }
        });
    }

    /** Same shape the web build used: <request id>-<start ms>-<seconds>s.<ext> */
    private String segmentName(long startedAtMs) {
        if (requestId == null || startedAtMs <= 0L) return null;
        long secs = Math.max(1L, Math.round((System.currentTimeMillis() - startedAtMs) / 1000.0));
        return requestId + "-" + startedAtMs + "-" + secs + "s.mp4";
    }

    /** A recording segment closed by a lens switch: upload it while the session keeps running. */
    private void uploadSegment(final File file, final long startedAtMs) {
        final String name = segmentName(startedAtMs);
        if (file == null || name == null || sessionUserId == null) return;
        SessionStore.addPending(this, file.getAbsolutePath(), name, sessionUserId);
        new CamUploader(this).uploadWithRetry(file, name, sessionUserId, new CamUploader.Done() {
            @Override
            public void onResult(boolean ok, String detail) {
                Log.i(TAG, "segment upload " + (ok ? "ok " : "failed ") + detail);
                if (ok) {
                    try {
                        file.delete();
                    } catch (Exception ignored) {
                    }
                }
            }
        });
    }

    private void notifyEnded(String reason) {
        EndListener l = endListener;
        if (l != null) {
            try {
                l.onSessionEnded(reason);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiping the app away used to end the session. It no longer does: the session
        // belongs to the service, and only the panel or an explicit stop ends it.
        Log.i(TAG, "task removed; session stays up");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (camera != null) camera.stop();
        } catch (Exception ignored) {
        }
        try {
            if (publisher != null) publisher.stop();
        } catch (Exception ignored) {
        }
        try {
            if (realtime != null) realtime.close();
        } catch (Exception ignored) {
        }
        try {
            if (uploader != null) uploader.cancel();
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {
        }
        try {
            if (worker != null) worker.quitSafely();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
