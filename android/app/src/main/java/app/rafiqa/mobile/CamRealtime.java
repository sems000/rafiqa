package app.rafiqa.mobile;

import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * The signalling room the web build used: Supabase Realtime, channel "cam:<request id>".
 * Speaks the Phoenix protocol directly, because once the WebView is gone nothing else
 * can carry the offer, the answer or the ICE candidates.
 */
final class CamRealtime {

    private static final String TAG = "RafiqaSignal";

    interface Listener {
        void onJoined();
        void onBroadcast(String event, JSONObject payload);
        void onGone(String reason);
    }

    private final String url;
    private final String topic;
    private final Listener listener;
    private final HandlerThread thread;
    private final Handler handler;
    private final OkHttpClient http;
    private final Runnable heartbeat;

    private WebSocket ws;
    private int ref = 0;
    private String joinRef;
    private boolean joined = false;
    private boolean closed = false;
    private int retries = 0;

    CamRealtime(String supabaseUrl, String apiKey, String requestId, Listener listener) {
        String base = supabaseUrl == null ? "" : supabaseUrl.trim();
        if (base.startsWith("https://")) base = "wss://" + base.substring("https://".length());
        else if (base.startsWith("http://")) base = "ws://" + base.substring("http://".length());
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        this.url = base + "/realtime/v1/websocket?apikey=" + apiKey + "&vsn=1.0.0";
        this.topic = "realtime:cam:" + requestId;
        this.listener = listener;
        this.thread = new HandlerThread("rafiqa-signal");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
        this.http = new OkHttpClient.Builder()
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build();
        this.heartbeat = new Runnable() {
            @Override
            public void run() {
                if (closed) return;
                try {
                    JSONObject o = new JSONObject();
                    o.put("topic", "phoenix");
                    o.put("event", "heartbeat");
                    o.put("payload", new JSONObject());
                    o.put("ref", String.valueOf(++ref));
                    sendRaw(o.toString());
                } catch (Exception ignored) {
                }
                handler.postDelayed(this, 20000);
            }
        };
    }

    void connect() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                open();
            }
        });
    }

    private void open() {
        if (closed) return;
        Request req = new Request.Builder().url(url).build();
        ws = http.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                join();
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                handle(text);
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                Log.w(TAG, "socket failed: " + t);
                scheduleReconnect();
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                scheduleReconnect();
            }
        });
    }

    private void join() {
        try {
            joinRef = String.valueOf(++ref);
            JSONObject payload = new JSONObject();
            JSONObject config = new JSONObject();
            JSONObject broadcast = new JSONObject();
            broadcast.put("self", false);
            broadcast.put("ack", false);
            config.put("broadcast", broadcast);
            JSONObject presence = new JSONObject();
            presence.put("key", "");
            config.put("presence", presence);
            payload.put("config", config);
            JSONObject o = new JSONObject();
            o.put("topic", topic);
            o.put("event", "phx_join");
            o.put("payload", payload);
            o.put("ref", joinRef);
            o.put("join_ref", joinRef);
            sendRaw(o.toString());
            handler.removeCallbacks(heartbeat);
            handler.postDelayed(heartbeat, 15000);
        } catch (Exception e) {
            Log.w(TAG, "join: " + e.getMessage());
        }
    }

    private void handle(String text) {
        try {
            JSONObject m = new JSONObject(text);
            String event = m.optString("event", "");
            if ("phx_reply".equals(event)) {
                String r = m.optString("ref", "");
                JSONObject payload = m.optJSONObject("payload");
                String status = payload == null ? "" : payload.optString("status", "");
                if (joinRef != null && joinRef.equals(r) && "ok".equals(status) && !joined) {
                    joined = true;
                    retries = 0;
                    listener.onJoined();
                }
                return;
            }
            if ("broadcast".equals(event)) {
                JSONObject payload = m.optJSONObject("payload");
                if (payload == null) return;
                String inner = payload.optString("event", "");
                JSONObject body = payload.optJSONObject("payload");
                listener.onBroadcast(inner, body == null ? new JSONObject() : body);
                return;
            }
            if ("phx_error".equals(event) || "phx_close".equals(event)) {
                scheduleReconnect();
            }
        } catch (Exception e) {
            Log.w(TAG, "message: " + e.getMessage());
        }
    }

    private void scheduleReconnect() {
        if (closed) return;
        if (joined) {
            joined = false;
            listener.onGone("socket_closed");
        }
        if (retries >= 12) return;
        retries++;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                open();
            }
        }, Math.min(30000, 2000 * retries));
    }

    /** Sends one broadcast on the room, in the same shape supabase-js uses. */
    void send(String event, JSONObject payload) {
        try {
            JSONObject o = new JSONObject();
            o.put("topic", topic);
            o.put("event", "broadcast");
            JSONObject inner = new JSONObject();
            inner.put("type", "broadcast");
            inner.put("event", event);
            inner.put("payload", payload == null ? new JSONObject() : payload);
            o.put("payload", inner);
            o.put("ref", String.valueOf(++ref));
            if (joinRef != null) o.put("join_ref", joinRef);
            sendRaw(o.toString());
        } catch (Exception ignored) {
        }
    }

    private void sendRaw(String text) {
        WebSocket w = ws;
        if (w != null) w.send(text);
    }

    void close() {
        closed = true;
        handler.removeCallbacks(heartbeat);
        try {
            if (ws != null) {
                ws.close(1000, "bye");
                ws.cancel();
            }
        } catch (Exception ignored) {
        }
        ws = null;
        try {
            thread.quitSafely();
        } catch (Exception ignored) {
        }
    }
}
