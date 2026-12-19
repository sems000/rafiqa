package app.rafiqa.mobile;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.util.Log;

import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.CapturerObserver;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.util.Collections;
import java.util.List;

/**
 * Publishes the camera and the microphone to the panel over the same WebRTC room the
 * web build used, so «افتح البث» keeps working with no change on the admin side.
 * The camera frames arrive from a SurfaceTexture shared with the recorder.
 */
final class CamPublisher {

    private static final String TAG = "RafiqaRtc";

    interface Listener {
        void onLocalOffer(String sdp);
        void onLocalIce(JSONObject candidate);
        void onState(String state);
    }

    private final Context ctx;
    private final List<PeerConnection.IceServer> iceServers;
    private final boolean withAudio;
    private final Listener listener;

    private EglBase eglBase;
    private SurfaceTextureHelper helper;
    private PeerConnectionFactory factory;
    private org.webrtc.audio.JavaAudioDeviceModule adm;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private AudioSource audioSource;
    private AudioTrack audioTrack;
    private PeerConnection pc;
    private SurfaceCapturer capturer;
    private boolean offering = false;
    private boolean closed = false;

    CamPublisher(Context ctx, List<PeerConnection.IceServer> iceServers, boolean withAudio, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.iceServers = iceServers;
        this.withAudio = withAudio;
        this.listener = listener;
    }

    /** The texture the camera writes into; hand it to the camera before startCapture. */
    SurfaceTexture surfaceTexture() {
        return helper == null ? null : helper.getSurfaceTexture();
    }

    void prepare() {
        if (factory != null) return;
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions());
        eglBase = EglBase.create();
        helper = SurfaceTextureHelper.create("rafiqa-capture", eglBase.getEglBaseContext());
        adm = org.webrtc.audio.JavaAudioDeviceModule.builder(ctx)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .createAudioDeviceModule();
        factory = PeerConnectionFactory.builder()
                .setOptions(new PeerConnectionFactory.Options())
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
        videoSource = factory.createVideoSource(false);
        capturer = new SurfaceCapturer();
        capturer.initialize(helper, ctx, videoSource.getCapturerObserver());
        videoTrack = factory.createVideoTrack("rafiqa-video", videoSource);
        videoTrack.setEnabled(true);
        if (withAudio) {
            audioSource = factory.createAudioSource(new MediaConstraints());
            audioTrack = factory.createAudioTrack("rafiqa-audio", audioSource);
            audioTrack.setEnabled(true);
        }
    }

    void startCapture(int width, int height, int rotationDegrees) {
        if (capturer == null) return;
        try {
            helper.setFrameRotation(rotationDegrees);
        } catch (Exception ignored) {
        }
        capturer.startCapture(width, height, 30);
    }

    /** The lens changed: keep the same track, just turn the frames the right way up. */
    void setRotation(int degrees) {
        try {
            if (helper != null) helper.setFrameRotation(degrees);
        } catch (Exception ignored) {
        }
    }

    private void ensurePeerConnection() {
        if (pc != null) return;
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(iceServers);
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        pc = factory.createPeerConnection(cfg, new PeerConnection.Observer() {
            @Override
            public void onSignalingChange(PeerConnection.SignalingState s) {
            }

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                listener.onState(String.valueOf(s));
            }

            @Override
            public void onIceConnectionReceivingChange(boolean b) {
            }

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
            }

            @Override
            public void onIceCandidate(IceCandidate c) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("candidate", c.sdp);
                    o.put("sdpMid", c.sdpMid);
                    o.put("sdpMLineIndex", c.sdpMLineIndex);
                    listener.onLocalIce(o);
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onIceCandidatesRemoved(IceCandidate[] candidates) {
            }

            @Override
            public void onAddStream(org.webrtc.MediaStream stream) {
            }

            @Override
            public void onRemoveStream(org.webrtc.MediaStream stream) {
            }

            @Override
            public void onDataChannel(org.webrtc.DataChannel channel) {
            }

            @Override
            public void onRenegotiationNeeded() {
            }
        });
        if (pc == null) {
            listener.onState("pc_failed");
            return;
        }
        pc.addTrack(videoTrack, Collections.singletonList("rafiqa"));
        if (audioTrack != null) pc.addTrack(audioTrack, Collections.singletonList("rafiqa"));
    }

    /** The panel sends "join"; answer it with an offer. */
    void offer() {
        if (closed) return;
        ensurePeerConnection();
        if (pc == null || offering) return;
        offering = true;
        pc.createOffer(new SdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                pc.setLocalDescription(new SdpObserver() {
                    @Override
                    public void onCreateSuccess(SessionDescription s) {
                    }

                    @Override
                    public void onSetSuccess() {
                        offering = false;
                        SessionDescription local = pc.getLocalDescription();
                        if (local != null) listener.onLocalOffer(local.description);
                    }

                    @Override
                    public void onCreateFailure(String s) {
                    }

                    @Override
                    public void onSetFailure(String s) {
                        offering = false;
                        Log.w(TAG, "setLocal: " + s);
                    }
                }, sdp);
            }

            @Override
            public void onSetSuccess() {
            }

            @Override
            public void onCreateFailure(String s) {
                offering = false;
                Log.w(TAG, "createOffer: " + s);
            }

            @Override
            public void onSetFailure(String s) {
                offering = false;
            }
        }, new MediaConstraints());
    }

    void acceptAnswer(String sdp) {
        if (pc == null || sdp == null) return;
        pc.setRemoteDescription(new SdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription s) {
            }

            @Override
            public void onSetSuccess() {
            }

            @Override
            public void onCreateFailure(String s) {
            }

            @Override
            public void onSetFailure(String s) {
                Log.w(TAG, "setRemote: " + s);
            }
        }, new SessionDescription(SessionDescription.Type.ANSWER, sdp));
    }

    void addRemoteIce(JSONObject c) {
        if (pc == null || c == null) return;
        try {
            String cand = c.optString("candidate", "");
            if (cand.length() == 0) return;
            String mid = c.isNull("sdpMid") ? null : c.optString("sdpMid", null);
            int idx = c.optInt("sdpMLineIndex", 0);
            pc.addIceCandidate(new IceCandidate(mid, idx, cand));
        } catch (Exception ignored) {
        }
    }

    void stop() {
        closed = true;
        try {
            if (capturer != null) capturer.stopCapture();
        } catch (Exception ignored) {
        }
        try {
            if (pc != null) {
                pc.close();
                pc.dispose();
            }
        } catch (Exception ignored) {
        }
        pc = null;
        try {
            if (videoTrack != null) videoTrack.dispose();
        } catch (Exception ignored) {
        }
        try {
            if (videoSource != null) videoSource.dispose();
        } catch (Exception ignored) {
        }
        try {
            if (audioTrack != null) audioTrack.dispose();
        } catch (Exception ignored) {
        }
        try {
            if (audioSource != null) audioSource.dispose();
        } catch (Exception ignored) {
        }
        try {
            if (factory != null) factory.dispose();
        } catch (Exception ignored) {
        }
        try {
            if (adm != null) adm.release();
        } catch (Exception ignored) {
        }
        try {
            if (helper != null) helper.dispose();
        } catch (Exception ignored) {
        }
        try {
            if (eglBase != null) eglBase.release();
        } catch (Exception ignored) {
        }
        helper = null;
        factory = null;
    }

    /** Frames come from the SurfaceTexture the camera also records from. */
    private final class SurfaceCapturer implements VideoCapturer, VideoSink {
        private CapturerObserver observer;
        private boolean capturing = false;

        @Override
        public void initialize(SurfaceTextureHelper helper, Context context, CapturerObserver capturerObserver) {
            this.observer = capturerObserver;
        }

        @Override
        public void startCapture(int width, int height, int fps) {
            if (helper == null || observer == null) return;
            helper.setTextureSize(width, height);
            helper.startListening(this);
            observer.onCapturerStarted(true);
            capturing = true;
        }

        @Override
        public void stopCapture() {
            capturing = false;
            try {
                if (helper != null) helper.stopListening();
            } catch (Exception ignored) {
            }
            try {
                if (observer != null) observer.onCapturerStopped();
            } catch (Exception ignored) {
            }
        }

        @Override
        public void changeCaptureFormat(int width, int height, int fps) {
        }

        @Override
        public void dispose() {
            capturing = false;
        }

        @Override
        public boolean isScreencast() {
            return false;
        }

        @Override
        public void onFrame(VideoFrame frame) {
            try {
                CapturerObserver o = observer;
                if (o != null && capturing) o.onFrameCaptured(frame);
            } catch (Exception e) {
                Log.w(TAG, "frame: " + e.getMessage());
            } finally {
                frame.release();
            }
        }
    }
}
