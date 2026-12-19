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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;
import java.util.List;

/**
 * One camera, two consumers: the recorder writes the file, and a SurfaceTexture feeds
 * WebRTC. Opening the camera twice is not possible, so both outputs are attached to a
 * single camera session.
 */
final class CamCamera {

    private static final String TAG = "RafiqaCam";

    interface Listener {
        void onReady(int width, int height, int rotationDegrees);
        void onError(String message);
    }

    private final Context ctx;
    private final SurfaceTexture texture;
    private final File outFile;
    private final boolean withAudio;
    private final Listener listener;
    private boolean released = false;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaRecorder recorder;
    private Surface textureSurface;
    private int rotationDegrees = 0;
    private boolean started = false;
    private boolean stopping = false;

    CamCamera(Context ctx, SurfaceTexture texture, File outFile, boolean withAudio, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.texture = texture;
        this.outFile = outFile;
        this.withAudio = withAudio;
        this.listener = listener;
    }

    void start() {
        thread = new HandlerThread("rafiqa-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                open();
            }
        });
    }

    private void open() {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                fail("no_camera_service");
                return;
            }
            String id = null;
            CameraCharacteristics chars = null;
            for (String candidate : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(candidate);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    id = candidate;
                    chars = c;
                    break;
                }
            }
            if (id == null) {
                fail("no_front_camera");
                return;
            }
            final Size size = pickSize(chars);
            if (size == null) {
                fail("no_capture_size");
                return;
            }
            rotationDegrees = computeRotation(chars);
            prepareRecorder(size);
            texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
            textureSurface = new Surface(texture);
            final String cameraId = id;
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    device = camera;
                    createSession(size);
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    try {
                        camera.close();
                    } catch (Exception ignored) {
                    }
                    device = null;
                    fail("camera_disconnected");
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    try {
                        camera.close();
                    } catch (Exception ignored) {
                    }
                    device = null;
                    fail("camera_error_" + error);
                }
            }, handler);
        } catch (SecurityException e) {
            fail("camera_permission");
        } catch (Exception e) {
            fail("camera_open_failed: " + e.getMessage());
        }
    }

    private Size pickSize(CameraCharacteristics chars) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return null;
        Size[] tex = map.getOutputSizes(SurfaceTexture.class);
        Size[] rec = null;
        try {
            rec = map.getOutputSizes(MediaRecorder.class);
        } catch (Exception ignored) {
        }
        if (tex == null || tex.length == 0) return null;
        List<Size> candidates = new ArrayList<Size>();
        for (Size t : tex) {
            if (rec != null) {
                boolean both = false;
                for (Size r : rec) {
                    if (r.getWidth() == t.getWidth() && r.getHeight() == t.getHeight()) {
                        both = true;
                        break;
                    }
                }
                if (!both) continue;
            }
            if (t.getWidth() > 1280 || t.getHeight() > 1280) continue;
            candidates.add(t);
        }
        if (candidates.isEmpty()) {
            for (Size t : tex) {
                if (t.getWidth() <= 1280 && t.getHeight() <= 1280) candidates.add(t);
            }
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

    private int computeRotation(CameraCharacteristics chars) {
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

    private void prepareRecorder(Size size) throws Exception {
        recorder = new MediaRecorder();
        if (withAudio) recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setOutputFile(outFile.getAbsolutePath());
        recorder.setVideoEncodingBitRate(2000000);
        recorder.setVideoFrameRate(30);
        recorder.setVideoSize(size.getWidth(), size.getHeight());
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        if (withAudio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(64000);
            recorder.setAudioSamplingRate(44100);
        }
        recorder.setOrientationHint(rotationDegrees);
        recorder.prepare();
    }

    private void createSession(final Size size) {
        try {
            final Surface recSurface = recorder.getSurface();
            List<Surface> surfaces = Arrays.asList(recSurface, textureSurface);
            device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        b.addTarget(recSurface);
                        b.addTarget(textureSurface);
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        session.setRepeatingRequest(b.build(), null, handler);
                        recorder.start();
                        started = true;
                        listener.onReady(size.getWidth(), size.getHeight(), rotationDegrees);
                    } catch (Exception e) {
                        fail("session_start_failed: " + e.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    fail("session_config_failed");
                }
            }, handler);
        } catch (Exception e) {
            fail("session_create_failed: " + e.getMessage());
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

    private void releaseAll() {
        if (released) return;
        released = true;
        try {
            if (session != null) {
                session.stopRepeating();
                session.close();
            }
        } catch (Exception ignored) {
        }
        session = null;
        if (recorder != null) {
            if (started) {
                try {
                    recorder.stop();
                } catch (Exception e) {
                    Log.w(TAG, "recorder stop: " + e.getMessage());
                }
            }
            try {
                recorder.reset();
            } catch (Exception ignored) {
            }
            try {
                recorder.release();
            } catch (Exception ignored) {
            }
            recorder = null;
        }
        started = false;
        try {
            if (textureSurface != null) textureSurface.release();
        } catch (Exception ignored) {
        }
        textureSurface = null;
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        device = null;
    }
}
