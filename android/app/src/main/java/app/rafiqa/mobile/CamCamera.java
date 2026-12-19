package app.rafiqa.mobile;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One camera, two consumers: the recorder writes the file, and a SurfaceTexture feeds
 * WebRTC. Opening the camera twice is not possible, so both outputs are attached to a
 * single camera session.
 *
 * The lens can be switched while the session runs. The recorder surface and the texture
 * are kept across the switch, so the file stays one file and the stream stays one stream.
 */
final class CamCamera {

    private static final String TAG = "RafiqaCam";

    interface Listener {
        void onReady(int width, int height, int rotationDegrees);
        void onError(String message);
        void onLensChanged(boolean back, int rotationDegrees, long gapMs);
        void onLensUnavailable(String reason);
        /** A finished recording segment, ready to upload. */
        void onSegment(java.io.File file, long startedAtMs);
    }

    private final Context ctx;
    private final SurfaceTexture texture;
    private final File dir;
    private final String requestId;
    private final boolean withAudio;
    private final Listener listener;
    private File currentFile;
    private long currentStartMs = 0L;
    private long switchStartedAt = 0L;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaRecorder recorder;
    private Surface textureSurface;
    private Surface recorderSurface;
    private Size size;
    private boolean facingBack = false;
    private boolean lastGoodBack = false;
    private boolean canSwitch = false;
    private int frontRotation = 0;
    private int backRotation = 0;
    private boolean started = false;
    private boolean stopping = false;
    private boolean released = false;

    CamCamera(Context ctx, SurfaceTexture texture, File dir, String requestId, boolean withAudio, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.texture = texture;
        this.dir = dir;
        this.requestId = requestId;
        this.withAudio = withAudio;
        this.listener = listener;
    }

    File currentFile() { return currentFile; }

    long currentStartMs() { return currentStartMs; }

    void start() {
        thread = new HandlerThread("rafiqa-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                begin();
            }
        });
    }

    private void begin() {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                fail("no_camera_service");
                return;
            }
            String frontId = findId(cm, false);
            String backId = findId(cm, true);
            if (frontId == null) {
                fail("no_front_camera");
                return;
            }
            CameraCharacteristics fc = cm.getCameraCharacteristics(frontId);
            CameraCharacteristics bc = backId == null ? null : cm.getCameraCharacteristics(backId);
            size = pickSharedSize(fc, bc);
            if (size == null) {
                fail("no_capture_size");
                return;
            }
            canSwitch = bc != null && supports(bc, size);
            frontRotation = rotationFor(fc);
            backRotation = bc == null ? frontRotation : rotationFor(bc);
            texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
            textureSurface = new Surface(texture);
            openDevice(false, true);
        } catch (SecurityException e) {
            fail("camera_permission");
        } catch (Exception e) {
            fail("camera_open_failed: " + e.getMessage());
        }
    }

    private String findId(CameraManager cm, boolean back) throws CameraAccessException {
        for (String candidate : cm.getCameraIdList()) {
            CameraCharacteristics c = cm.getCameraCharacteristics(candidate);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing == null) continue;
            if (back && facing == CameraCharacteristics.LENS_FACING_BACK) return candidate;
            if (!back && facing == CameraCharacteristics.LENS_FACING_FRONT) return candidate;
        }
        return null;
    }

    private boolean supports(CameraCharacteristics chars, Size want) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return false;
        Size[] tex = map.getOutputSizes(SurfaceTexture.class);
        if (tex == null) return false;
        for (Size s : tex) {
            if (s.getWidth() == want.getWidth() && s.getHeight() == want.getHeight()) return true;
        }
        return false;
    }

    /** A size both lenses and the recorder can do, so switching never has to reconfigure the file. */
    private Size pickSharedSize(CameraCharacteristics front, CameraCharacteristics back) {
        StreamConfigurationMap fm = front.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (fm == null) return null;
        Size[] ftex = fm.getOutputSizes(SurfaceTexture.class);
        if (ftex == null) return null;
        StreamConfigurationMap bm = back == null ? null : back.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] btex = bm == null ? null : bm.getOutputSizes(SurfaceTexture.class);
        List<Size> candidates = new ArrayList<Size>();
        for (Size t : ftex) {
            if (t.getWidth() > 1280 || t.getHeight() > 1280) continue;
            boolean ok = true;
            if (btex != null) {
                ok = false;
                for (Size b : btex) {
                    if (b.getWidth() == t.getWidth() && b.getHeight() == t.getHeight()) {
                        ok = true;
                        break;
                    }
                }
            }
            if (ok) candidates.add(t);
        }
        if (candidates.isEmpty()) return null;
        Size best = candidates.get(0);
        long bestScore = Long.MAX_VALUE;
        for (Size s : candidates) {
            long px = (long) s.getWidth() * s.getHeight();
            long score = Math.abs(px - 1280L * 720L);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    private int rotationFor(CameraCharacteristics chars) {
        Integer sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensorOrientation = sensor == null ? 0 : sensor;
        int deviceRotation = 0;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && wm.getDefaultDisplay() != null) {
                int r = wm.getDefaultDisplay().getRotation();
                if (r == Surface.ROTATION_90) deviceRotation = 90;
                else if (r == Surface.ROTATION_180) deviceRotation = 180;
                else if (r == Surface.ROTATION_270) deviceRotation = 270;
            }
        } catch (Exception ignored) {
        }
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
        if (front) return (sensorOrientation + deviceRotation) % 360;
        return (sensorOrientation - deviceRotation + 360) % 360;
    }

    /** A new file per segment: a switch closes one file and opens the next with its own rotation. */
    private Surface prepareSegment(int rotation) throws Exception {
        currentFile = new File(dir, "rec-" + requestId + "-" + System.currentTimeMillis() + ".mp4");
        recorder = new MediaRecorder();
        if (withAudio) recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setOutputFile(currentFile.getAbsolutePath());
        recorder.setVideoEncodingBitRate(2000000);
        recorder.setVideoFrameRate(30);
        recorder.setVideoSize(size.getWidth(), size.getHeight());
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        if (withAudio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(64000);
            recorder.setAudioSamplingRate(44100);
        }
        recorder.setOrientationHint(rotation);
        recorder.prepare();
        return recorder.getSurface();
    }

    /** Switches the lens: the stream continues on the same texture, the recording splits into a new file. */
    void switchLens(final boolean back) {
        Handler h = handler;
        if (h == null || released) return;
        h.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                if (!canSwitch) {
                    listener.onLensUnavailable("one_camera");
                    return;
                }
                if (back == facingBack && device != null) {
                    listener.onLensChanged(back, back ? backRotation : frontRotation, 0L);
                    return;
                }
                // Close the session before touching the recorder, so no frame arrives at a
                // surface that is being released.
                closeCurrent();
                File done = finalizeSegment();
                long endedAt = System.currentTimeMillis();
                if (done != null) listener.onSegment(done, currentStartMs);
                switchStartedAt = endedAt;
                openDevice(back, false);
            }
        });
    }

    private void closeCurrent() {
        try {
            if (session != null) {
                session.stopRepeating();
                session.close();
            }
        } catch (Exception ignored) {
        }
        session = null;
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        device = null;
    }

    private void openDevice(final boolean back, final boolean first) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String id = cm == null ? null : findId(cm, back);
            if (id == null) {
                if (first) fail("no_front_camera");
                else listener.onLensUnavailable(back ? "no_back_camera" : "no_front_camera");
                return;
            }
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    device = camera;
                    createSession(back, first);
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    try {
                        camera.close();
                    } catch (Exception ignored) {
                    }
                    device = null;
                    onDeviceLost(back, first, "camera_disconnected");
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    try {
                        camera.close();
                    } catch (Exception ignored) {
                    }
                    device = null;
                    onDeviceLost(back, first, "camera_error_" + error);
                }
            }, handler);
        } catch (SecurityException e) {
            if (first) fail("camera_permission");
            else listener.onLensUnavailable("camera_permission");
        } catch (Exception e) {
            if (first) fail("camera_open_failed: " + e.getMessage());
            else listener.onLensUnavailable("open_failed");
        }
    }

    /** A switch that fails puts the session back on the lens that was working. */
    private void onDeviceLost(boolean back, boolean first, String reason) {
        if (first) {
            fail(reason);
            return;
        }
        listener.onLensUnavailable(reason);
        if (back != lastGoodBack) openDevice(lastGoodBack, false);
    }

    private void createSession(final boolean back, final boolean first) {
        try {
            int rotation = back ? backRotation : frontRotation;
            recorderSurface = prepareSegment(rotation);
            List<Surface> surfaces = Arrays.asList(recorderSurface, textureSurface);
            device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        b.addTarget(recorderSurface);
                        b.addTarget(textureSurface);
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        session.setRepeatingRequest(b.build(), null, handler);
                        facingBack = back;
                        lastGoodBack = back;
                        recorder.start();
                        started = true;
                        currentStartMs = System.currentTimeMillis();
                        if (first) {
                            listener.onReady(size.getWidth(), size.getHeight(), rotation);
                        } else {
                            long gap = switchStartedAt > 0 ? (currentStartMs - switchStartedAt) : 0L;
                            listener.onLensChanged(back, rotation, gap);
                        }
                    } catch (Exception e) {
                        if (first) fail("session_start_failed: " + e.getMessage());
                        else listener.onLensUnavailable("session_start_failed");
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (first) fail("session_config_failed");
                    else {
                        listener.onLensUnavailable("session_config_failed");
                        if (back != lastGoodBack) openDevice(lastGoodBack, false);
                    }
                }
            }, handler);
        } catch (Exception e) {
            if (first) fail("session_create_failed: " + e.getMessage());
            else listener.onLensUnavailable("session_create_failed");
        }
    }

    private void fail(String message) {
        Log.w(TAG, "camera: " + message);
        if (!stopping) {
            try {
                listener.onError(message);
            } catch (Exception ignored) {
            }
        }
    }

    /** Stops cleanly and finalizes the file. Safe to call from any thread, twice. */
    void stop() {
        if (released) return;
        stopping = true;
        Handler h = handler;
        if (h == null) {
            releaseAll();
            return;
        }
        // Wait for the recorder to stop and the file to close: the upload starts right after
        // this returns and must not read a file that is still being written.
        final CountDownLatch done = new CountDownLatch(1);
        h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    releaseAll();
                } finally {
                    done.countDown();
                }
            }
        });
        try {
            done.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        try {
            thread.quitSafely();
        } catch (Exception ignored) {
        }
    }

    private File finalizeSegment() {
        if (recorder == null) return null;
        File f = currentFile;
        if (started) {
            try {
                recorder.stop();
            } catch (Exception e) {
                Log.w(TAG, "recorder stop: " + e.getMessage());
            }
        }
        started = false;
        try {
            recorder.reset();
        } catch (Exception ignored) {
        }
        try {
            recorder.release();
        } catch (Exception ignored) {
        }
        recorder = null;
        try {
            if (recorderSurface != null) recorderSurface.release();
        } catch (Exception ignored) {
        }
        recorderSurface = null;
        if (f != null && f.exists() && f.length() > 0) return f;
        return null;
    }

    private void releaseAll() {
        if (released) return;
        released = true;
        closeCurrent();
        finalizeSegment();
        try {
            if (textureSurface != null) textureSurface.release();
        } catch (Exception ignored) {
        }
        textureSurface = null;
    }
}
