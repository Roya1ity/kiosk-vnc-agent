/*
 * kiosk-vnc-agent — droidVNC-NG를 고친 판에 더한 파일.
 *
 * Copyright (C) 2026 kiosk-vnc-agent contributors
 *
 * You can redistribute and/or modify this program under the terms of the
 * GNU General Public License version 2 as published by the Free Software
 * Foundation.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General
 * Public License for more details.
 */

package kioskagent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import net.christianbeier.droidvnc_ng.BuildConfig;
import net.christianbeier.droidvnc_ng.InputService;
import net.christianbeier.droidvnc_ng.R;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;


/**
 * 중계기와 늘 붙어 있는 가벼운 연결(대기 연결). 화면은 보내지 않는다.
 * 직원이 CRM에서 [접속]을 누르면 중계기가 "start"를 보내고, 그때만 SessionBridge가 화면 보내기를 켠다.
 *
 * 중계기와 주고받는 것(JSON 한 줄씩, TLS · 인증서 고정):
 *   → hello {role:agent, id, secret, app, model, os, sdk, a11y, capture, battery, sid}
 *   ← ok {label?, sid?} | err {code}
 *   ← ping {sid?}            → pong (+ state가 바뀌었으면 state)
 *   ← start {sid, tok, viewOnly?, scale?}  → session {sid, st: live|failed|ended, reason?, input?}
 *   ← stop {sid}
 *   ← label {label}
 *   ← forget                 → 등록 정보를 지우고 멈춘다(CRM에서 장비를 지웠을 때)
 */
public class AgentService extends Service {

    private static final String TAG = "KioskAgent";
    private static final int NOTIFICATION_ID = 21;
    private static final String CHANNEL_ID = "agent";
    public static final String ACTION_START_AGENT = "kioskagent.action.START_AGENT";
    public static final String EXTRA_REASON = "reason";

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 90000; // 중계기는 30초마다 ping
    private static final int MAX_LINE = 16 * 1024;

    private static volatile AgentService instance;

    private volatile boolean running;
    private Thread worker;
    private final Object wake = new Object();
    private boolean kicked;

    private volatile RelayLink ctrl;
    private volatile OutputStream ctrlOut;
    private SessionBridge session; // guarded by this
    private String lastStateSent;
    private ConnectivityManager.NetworkCallback netCallback;

    public static void startIfProvisioned(Context c, String reason) {
        if (!Agent.isProvisioned(c)) {
            Log.i(TAG, "startIfProvisioned(" + reason + "): not provisioned, not starting");
            return;
        }
        Intent i = new Intent(c, AgentService.class);
        i.setAction(ACTION_START_AGENT);
        i.putExtra(EXTRA_REASON, reason);
        ContextCompat.startForegroundService(c, i);
    }

    public static void stop(Context c) {
        c.stopService(new Intent(c, AgentService.class));
    }

    public static boolean isRunning() {
        return instance != null;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, getString(R.string.agent_channel_agent), NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        try {
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    Log.i(TAG, "network available, kicking reconnect");
                    kick();
                }
            };
            ((ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE)).registerDefaultNetworkCallback(netCallback);
        } catch (Exception e) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: " + e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Agent.isProvisioned(this)) {
            Log.i(TAG, "onStartCommand: not provisioned, stopping");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null) Log.i(TAG, "onStartCommand: " + intent.getStringExtra(EXTRA_REASON));
        A11y.ensure(this, false);
        if (worker == null || !worker.isAlive()) {
            running = true;
            worker = new Thread(this::loop, "agent-agent");
            worker.setDaemon(true);
            worker.start();
        } else {
            kick();
        }
        return START_STICKY; // 시스템이 죽여도 다시 살린다
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy");
        running = false;
        kick();
        closeCtrl();
        endSession("agent_stopped");
        try {
            if (netCallback != null)
                ((ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {}
        Agent.link = Agent.Link.STOPPED;
        instance = null;
        super.onDestroy();
    }

    // ── 대기 연결 ───────────────────────────────────────────────

    private void loop() {
        long backoff = 2000;
        while (running) {
            if (!Agent.isProvisioned(this)) {
                Log.i(TAG, "loop: credentials gone, stopping");
                running = false;
                stopSelf();
                break;
            }
            A11y.ensure(this, false);
            setLink(Agent.Link.CONNECTING, null);
            try {
                RelayLink s = RelayTls.connect(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
                ctrl = s;
                InputStream in = s.in();
                ctrlOut = s.out();

                JSONObject hello = stateJson();
                hello.put("t", "hello");
                hello.put("role", "agent");
                hello.put("v", 1);
                hello.put("id", Agent.getDeviceId(this));
                hello.put("secret", Agent.getDeviceSecret(this));
                hello.put("sid", currentSid() == null ? JSONObject.NULL : currentSid());
                RelayTls.writeLine(ctrlOut, hello.toString());

                String line = RelayTls.readLine(in, MAX_LINE);
                if (line == null) throw new java.io.IOException("relay closed during hello");
                JSONObject r = new JSONObject(line);
                if ("err".equals(r.optString("t"))) {
                    String code = r.optString("code", "error");
                    if ("forget".equals(code)) {
                        forget();
                        break;
                    }
                    throw new java.io.IOException("relay refused: " + code);
                }
                if (!"ok".equals(r.optString("t"))) throw new java.io.IOException("unexpected hello answer");
                if (r.has("label")) Agent.setLabel(this, r.optString("label", null));
                checkSessionStillValid(r);
                lastStateSent = stateJson().toString();
                backoff = 2000;
                Agent.lastError = null;
                setLink(Agent.Link.CONNECTED, null);
                Log.i(TAG, "connected to relay");

                while (running) {
                    String l = RelayTls.readLine(in, MAX_LINE);
                    if (l == null) throw new java.io.IOException("relay closed");
                    handle(new JSONObject(l));
                }
            } catch (Exception e) {
                if (running) Log.w(TAG, "control link: " + e);
                Agent.lastError = String.valueOf(e.getMessage());
            } finally {
                closeCtrl();
            }
            if (!running) break;
            setLink(Agent.Link.OFFLINE, Agent.lastError);
            waitKick(backoff);
            backoff = Math.min(backoff * 2, 60000);
        }
    }

    private void handle(JSONObject m) throws Exception {
        String t = m.optString("t");
        switch (t) {
            case "ping": {
                checkSessionStillValid(m);
                send(new JSONObject().put("t", "pong"));
                JSONObject st = stateJson();
                String s = st.toString();
                if (!s.equals(lastStateSent)) {
                    lastStateSent = s;
                    st.put("t", "state");
                    send(st);
                }
                break;
            }
            case "start": {
                String sid = m.getString("sid");
                String tok = m.getString("tok");
                boolean viewOnly = m.optBoolean("viewOnly", false);
                float scale = (float) m.optDouble("scale", 0);
                if (!Agent.isSafeToken(sid, 8, 64) || !Agent.isSafeToken(tok, 16, 256)) {
                    Log.w(TAG, "start: bad sid/tok");
                    break;
                }
                startSession(sid, tok, viewOnly, scale);
                break;
            }
            case "stop": {
                String sid = m.optString("sid", null);
                synchronized (this) {
                    if (session != null && (sid == null || sid.equals(session.sid))) session.stop("relay_stop");
                }
                break;
            }
            case "label":
                Agent.setLabel(this, m.optString("label", null));
                updateNotification();
                break;
            case "forget":
                forget();
                break;
            default:
                Log.d(TAG, "ignoring message " + t);
        }
    }

    /** 중계기가 알려 준 지금 세션(sid)과 우리 세션이 다르면 우리 것을 끝낸다(끊긴 채 남은 세션 정리). */
    private void checkSessionStillValid(JSONObject m) {
        if (!m.has("sid")) return;
        String relaySid = m.isNull("sid") ? null : m.optString("sid", null);
        synchronized (this) {
            if (session != null && !session.sid.equals(relaySid)) {
                Log.i(TAG, "session " + session.sid + " no longer known by relay, ending");
                session.stop("orphan");
            }
        }
    }

    private void forget() {
        Log.i(TAG, "relay says forget: clearing credentials");
        endSession("forgotten");
        Agent.clearCredentials(this);
        running = false;
        stopSelf();
    }

    private void send(JSONObject m) {
        OutputStream out = ctrlOut;
        if (out == null) return;
        try {
            RelayTls.writeLine(out, m.toString());
        } catch (Exception e) {
            Log.w(TAG, "send failed: " + e);
            closeCtrl();
        }
    }

    private JSONObject stateJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("app", BuildConfig.VERSION_NAME);
            o.put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim());
            o.put("os", "Android " + Build.VERSION.RELEASE);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("a11y", InputService.isConnected());
            o.put("a11yHeal", A11y.canWriteSecureSettings(this));
            o.put("capture", A11y.captureMode(this));
            o.put("battery", A11y.isIgnoringBattery(this));
        } catch (Exception ignored) {}
        return o;
    }

    // ── 세션 ───────────────────────────────────────────────────

    private synchronized String currentSid() {
        return session == null ? null : session.sid;
    }

    private void startSession(String sid, String tok, boolean viewOnly, float scale) {
        SessionBridge prev;
        SessionBridge next = new SessionBridge(this, sid, tok, viewOnly, scale, new SessionBridge.Listener() {
            @Override
            public void onLive(SessionBridge s, boolean input) {
                Agent.sessionId = s.sid;
                Agent.sessionSince = System.currentTimeMillis();
                updateNotification();
                try {
                    send(new JSONObject().put("t", "session").put("sid", s.sid).put("st", "live").put("input", input));
                } catch (Exception ignored) {}
            }

            @Override
            public void onEnded(SessionBridge s, boolean failed, String reason) {
                synchronized (AgentService.this) {
                    if (session == s) session = null;
                }
                if (s.sid.equals(Agent.sessionId)) {
                    Agent.sessionId = null;
                    Agent.sessionSince = 0;
                }
                updateNotification();
                try {
                    send(new JSONObject().put("t", "session").put("sid", s.sid).put("st", failed ? "failed" : "ended").put("reason", reason));
                } catch (Exception ignored) {}
            }
        });
        synchronized (this) {
            prev = session;
            session = next;
        }
        if (prev != null) prev.stop("replaced");
        Log.i(TAG, "starting session " + sid);
        next.start();
    }

    private void endSession(String reason) {
        SessionBridge s;
        synchronized (this) {
            s = session;
        }
        if (s != null) s.stop(reason);
    }

    // ── 도움 함수 ───────────────────────────────────────────────

    private void closeCtrl() {
        RelayLink s = ctrl;
        ctrl = null;
        ctrlOut = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void kick() {
        synchronized (wake) {
            kicked = true;
            wake.notifyAll();
        }
    }

    private void waitKick(long ms) {
        synchronized (wake) {
            if (!kicked) {
                try { wake.wait(ms); } catch (InterruptedException ignored) {}
            }
            kicked = false;
        }
    }

    private void setLink(Agent.Link l, String err) {
        boolean changed = Agent.link != l;
        Agent.link = l;
        if (err != null) Agent.lastError = err;
        if (changed) updateNotification();
    }

    private void updateNotification() {
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    private Notification buildNotification() {
        String text;
        switch (Agent.link) {
            case CONNECTED: text = getString(R.string.agent_agent_connected); break;
            case CONNECTING: text = getString(R.string.agent_agent_connecting); break;
            case OFFLINE: text = getString(R.string.agent_agent_offline); break;
            default: text = getString(R.string.agent_agent_starting);
        }
        Intent open = new Intent(this, StatusActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_normal)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(pi)
                .build();
    }
}
