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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;

import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import net.christianbeier.droidvnc_ng.Constants;
import net.christianbeier.droidvnc_ng.Defaults;
import net.christianbeier.droidvnc_ng.MainService;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;


/**
 * 원격 지원 한 번(세션). 순서:
 * 1) 조작(접근성) 확인 · 필요하면 다시 켬
 * 2) 중계기에 데이터 연결(TLS · 인증서 고정) — 세션 표로 짝을 찾는다
 * 3) 이 기기 안에서만 열리는 임시 구멍(127.0.0.1 · 한 번만 받음)을 연다
 * 4) VNC 서버를 「들어오는 포트 없이」 켜고, 그 임시 구멍으로 역연결시킨다
 * 5) 둘 사이 바이트를 그대로 넘긴다 — 한쪽이 끊기면 끝, VNC 서버도 끈다(화면 보내기 멈춤)
 */
public final class SessionBridge {

    private static final String TAG = "KioskSession";

    public interface Listener {
        void onLive(SessionBridge s, boolean input);
        void onEnded(SessionBridge s, boolean failed, String reason);
    }

    public final String sid;
    private final String token;
    private final boolean viewOnly;
    private final float scaling;
    private final Context ctx;
    private final Listener listener;

    private volatile RelayLink relay;
    private volatile ServerSocket local;
    private volatile Socket vnc;
    private volatile boolean stopping;
    private volatile String stopReason;
    private volatile boolean startedVnc;
    private final AtomicBoolean ended = new AtomicBoolean(false);

    public SessionBridge(Context ctx, String sid, String token, boolean viewOnly, float scaling, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.sid = sid;
        this.token = token;
        this.viewOnly = viewOnly;
        this.scaling = scaling;
        this.listener = listener;
    }

    public void start() {
        Thread t = new Thread(this::run, "agent-session");
        t.setDaemon(true);
        t.start();
    }

    /** 바깥에서 끝내기(중계기 명령 · 새 세션 · 서비스 종료). */
    public void stop(String reason) {
        stopReason = reason;
        stopping = true;
        closeQuietly(vnc);
        closeQuietly(relay);
        closeQuietly(local);
    }

    private static String accessKey(Context c) {
        return PreferenceManager.getDefaultSharedPreferences(c)
                .getString(Constants.PREFS_KEY_SETTINGS_ACCESS_KEY, new Defaults(c).getAccessKey());
    }

    private void run() {
        try {
            // 1) 조작
            boolean input = false;
            if (!viewOnly) {
                input = A11y.ensure(ctx, false) || A11y.waitConnected(2500);
                if (!input) {
                    // 「켜짐」으로 적혀 있는데 안 붙었으면 한 번 껐다 켠다
                    A11y.ensure(ctx, true);
                    input = A11y.waitConnected(3000);
                }
            }
            if (stopping) throw new IOException("stopped");

            // 2) 중계기 데이터 연결
            relay = RelayTls.connect(15000, 20000);
            JSONObject hello = new JSONObject();
            hello.put("t", "hello");
            hello.put("role", "data");
            hello.put("v", 1);
            hello.put("sid", sid);
            hello.put("tok", token);
            RelayTls.writeLine(relay.out(), hello.toString());
            String line = RelayTls.readLine(relay.in(), 4096);
            if (line == null) throw new IOException("relay closed");
            JSONObject r = new JSONObject(line);
            if (!"ok".equals(r.optString("t"))) throw new IOException("relay refused data: " + r.optString("code"));
            relay.setSoTimeout(0); // 화면이 멈춰 있으면 한참 조용할 수 있다. 살아 있는지는 대기 연결이 본다.
            if (stopping) throw new IOException("stopped");

            // 3) 기기 안 임시 구멍
            local = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            local.setSoTimeout(30000);

            // 4) VNC 서버 켜기(들어오는 포트 없음) → 역연결
            stopVncAndWait(3000); // 지난 세션이 남아 있으면 먼저 끈다
            if (!startVncAndWait(input, 25000)) throw new IOException("capture start failed");
            startedVnc = true;
            if (stopping) throw new IOException("stopped");

            Intent rev = new Intent(ctx, MainService.class);
            rev.setAction(MainService.ACTION_CONNECT_REVERSE);
            rev.putExtra(MainService.EXTRA_ACCESS_KEY, accessKey(ctx));
            rev.putExtra(MainService.EXTRA_REQUEST_ID, "agent-rev-" + sid);
            rev.putExtra(MainService.EXTRA_HOST, "127.0.0.1");
            rev.putExtra(MainService.EXTRA_PORT, local.getLocalPort());
            rev.putExtra(MainService.EXTRA_RECONNECT_TRIES, 0);
            ContextCompat.startForegroundService(ctx, rev);

            vnc = local.accept();      // VNC 서버가 붙는다
            closeQuietly(local);       // 한 번만 받고 바로 닫는다(다른 앱이 끼어들 틈을 없앰)
            local = null;
            vnc.setTcpNoDelay(true);

            listener.onLive(this, input);

            // 5) 넘기기
            final Socket a = vnc;
            final RelayLink b = relay;
            final InputStream aIn = a.getInputStream();
            final OutputStream aOut = a.getOutputStream();
            Thread up = new Thread(() -> pump(aIn, b.out(), a, b), "agent-pump-up");
            up.setDaemon(true);
            up.start();
            pump(b.in(), aOut, a, b);
            try { up.join(2000); } catch (InterruptedException ignored) {}
            end(false, stopReason != null ? stopReason : "closed");
        } catch (Exception e) {
            Log.w(TAG, "session " + sid + " ended: " + e);
            if (stopping) end(false, stopReason != null ? stopReason : "stopped");
            else end(true, reasonOf(e));
        }
    }

    private static String reasonOf(Exception e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("capture")) return "capture";
        if (m.contains("refused data")) return "relay_refused";
        if (m.startsWith("ws:")) return "ws";
        if (e instanceof java.net.SocketTimeoutException) return "timeout";
        if (e instanceof javax.net.ssl.SSLException || m.contains("pinned")) return "tls";
        return "io";
    }

    /** 한쪽에서 읽어 다른 쪽에 쓴다. 어느 쪽이든 끝나면 둘 다 닫아 반대 방향 펌프도 끝나게 한다. */
    private void pump(InputStream in, OutputStream out, java.io.Closeable a, java.io.Closeable b) {
        byte[] buf = new byte[32 * 1024];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly(a);
            closeQuietly(b);
        }
    }

    private void end(boolean failed, String reason) {
        if (!ended.compareAndSet(false, true)) return;
        closeQuietly(vnc);
        closeQuietly(relay);
        closeQuietly(local);
        if (startedVnc || failed) stopVnc();
        listener.onEnded(this, failed, reason);
    }

    private boolean startVncAndWait(boolean input, long timeoutMs) throws InterruptedException {
        final String reqId = "agent-start-" + sid;
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = {false};
        BroadcastReceiver rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (reqId.equals(intent.getStringExtra(MainService.EXTRA_REQUEST_ID))) {
                    ok[0] = intent.getBooleanExtra(MainService.EXTRA_REQUEST_SUCCESS, false);
                    latch.countDown();
                }
            }
        };
        ContextCompat.registerReceiver(ctx, rx, new IntentFilter(MainService.ACTION_START), ContextCompat.RECEIVER_NOT_EXPORTED);
        try {
            Intent start = new Intent(ctx, MainService.class);
            start.setAction(MainService.ACTION_START);
            start.putExtra(MainService.EXTRA_ACCESS_KEY, accessKey(ctx));
            start.putExtra(MainService.EXTRA_REQUEST_ID, reqId);
            start.putExtra(MainService.EXTRA_PORT, -1);              // 들어오는 포트를 열지 않는다
            // VNC 비밀번호는 넣지 않는다 — libvncserver는 역연결이면 비밀번호를 건너뛴다(auth.c).
            // 바깥은 TLS(지문 고정) + 기기 비밀 + 한 번만 쓰는 세션 표가 지키고, 역연결 상대는 기기 안 임시 구멍뿐이다.
            start.putExtra(MainService.EXTRA_PASSWORD, "");
            start.putExtra(MainService.EXTRA_VIEW_ONLY, !input);
            start.putExtra(MainService.EXTRA_FILE_TRANSFER, false);
            // FORK: 조작 세션이면 직원 마우스 포인터를 키오스크 화면에 그린다(원본 「Mouse Cursors」 · 접근성 오버레이라 터치 · 포커스를 막지 않음).
            // 서버가 마우스 모양을 안 보내(cursor = NULL) 직원 브라우저엔 포인터가 없었다 — 그린 포인터가 화면에 찍혀 직원에게도 보인다(2026-12-03).
            start.putExtra(MainService.EXTRA_SHOW_POINTERS, input);
            if (scaling > 0) start.putExtra(MainService.EXTRA_SCALING, scaling);
            MainService.addFallbackScreenCaptureIfNotAppOp(ctx, start);
            ContextCompat.startForegroundService(ctx, start);
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "startVncAndWait: no answer in " + timeoutMs + "ms");
                return MainService.isServerActive();
            }
            return ok[0];
        } finally {
            try { ctx.unregisterReceiver(rx); } catch (Exception ignored) {}
        }
    }

    private void stopVnc() {
        if (!MainService.isServerActive() && !startedVnc) return;
        try {
            Intent stop = new Intent(ctx, MainService.class);
            stop.setAction(MainService.ACTION_STOP);
            stop.putExtra(MainService.EXTRA_ACCESS_KEY, accessKey(ctx));
            stop.putExtra(MainService.EXTRA_REQUEST_ID, "agent-stop-" + sid);
            ContextCompat.startForegroundService(ctx, stop);
        } catch (Exception e) {
            Log.w(TAG, "stopVnc: " + e);
        }
    }

    private void stopVncAndWait(long timeoutMs) {
        if (!MainService.isServerActive()) return;
        Log.i(TAG, "stopping leftover VNC server first");
        try {
            Intent stop = new Intent(ctx, MainService.class);
            stop.setAction(MainService.ACTION_STOP);
            stop.putExtra(MainService.EXTRA_ACCESS_KEY, accessKey(ctx));
            stop.putExtra(MainService.EXTRA_REQUEST_ID, "agent-stop-leftover");
            ContextCompat.startForegroundService(ctx, stop);
        } catch (Exception ignored) {}
        long end = System.currentTimeMillis() + timeoutMs;
        while (MainService.isServerActive() && System.currentTimeMillis() < end) {
            try { Thread.sleep(100); } catch (InterruptedException e) { return; }
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) {}
    }

    private static void closeQuietly(ServerSocket c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) {}
    }
}
