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
import android.app.RemoteInput;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import net.christianbeier.droidvnc_ng.BuildConfig;
import net.christianbeier.droidvnc_ng.R;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import kioskagent.adb.AdbKey;
import kioskagent.adb.AdbPairing;
import kioskagent.adb.AdbPortScan;
import kioskagent.adb.AdbShell;

/**
 * [자동 설정]이 도는 동안 떠 있는 서비스 — 페어링 숫자를 받고, 이 기기 무선 디버깅을 찾아(mDNS) 페어링 · 연결 · 권한 넣기 ·
 * 무선 디버깅 끄기까지 한다. 10분 안에 못 끝내면 멈춘다. 흐름은 {@link AutoSetup}.
 * <p>
 * 숫자는 두 길로 온다: ① 알림 칸 [숫자 넣기](현장) ② 직원이 PC CRM에 넣은 숫자 — 등록된 기기면 3초마다 기기 비밀로 받아 가며
 * 지금 단계도 알린다({@link CrmApi#setupPoll} · 2026-12-03). 안드로이드 12 이상은 알림 칸을 끝까지 내리면 페어링 창이 닫혀서,
 * 원격 프로그램으로 들어간 직원은 ②가 편하다.
 */
public class AutoSetupService extends Service {

    static final String ACTION_START = "kioskagent.action.AUTO_SETUP_START";
    static final String ACTION_CODE = "kioskagent.action.AUTO_SETUP_CODE";
    static final String ACTION_STOP = "kioskagent.action.AUTO_SETUP_STOP";
    private static final String KEY_CODE = "pairing_code";
    private static final String CHANNEL_ID = "autosetup";
    private static final int NOTIFICATION_ID = 41;
    private static final String TAG = "KioskAutoSetup";
    private static final String PAIRING_TYPE = "_adb-tls-pairing._tcp";
    private static final String CONNECT_TYPE = "_adb-tls-connect._tcp";
    private static final long GIVE_UP_MS = 10 * 60_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private NsdManager nsd;
    private NsdManager.DiscoveryListener pairingListener, connectListener;
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private boolean resolving;
    private volatile int pairingPort = -1;
    private volatile int connectPort = -1;
    private volatile boolean busy;
    private volatile boolean finished;
    private volatile boolean triedDirect;

    private final Runnable giveUp = () -> finish(getString(R.string.agent_auto_timeout), false);

    // ── CRM에서 숫자 받기(등록된 기기만) ──
    private static final long POLL_MS = 3000;
    /** CRM 묻기는 따로 한 줄로 — 페어링하는 일꾼(worker)이 바쁠 때도 단계를 알린다. */
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final AtomicBoolean pollInFlight = new AtomicBoolean();
    /** CRM에 알릴 지금 단계(서버 `VNC_SETUP_STATES`). */
    private volatile String crmState = "waiting";
    private volatile String crmMessage;
    /** CRM이 이 기기를 모른다고 하면(401) 그만 묻는다. */
    private volatile boolean crmOff;
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (finished || crmOff) return;
            pollCrm();
            main.postDelayed(this, POLL_MS);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            finish(getString(R.string.agent_auto_cancelled), false);
            return START_NOT_STICKY;
        }
        if (ACTION_CODE.equals(action)) {
            Bundle results = RemoteInput.getResultsFromIntent(intent);
            CharSequence code = results == null ? null : results.getCharSequence(KEY_CODE);
            onCode(code == null ? "" : code.toString());
            return START_NOT_STICKY;
        }
        // 시작
        finished = false;
        busy = false;
        triedDirect = false;
        crmState = "waiting";
        crmMessage = null;
        crmOff = false;
        createChannel();
        Notification n = notification(getString(R.string.agent_auto_waiting_code), true);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        // 개발자 옵션 안내가 떠 있으면 그대로 둔다(화면이 begin()에서 먼저 적는다 — 서비스는 그 뒤에 뜬다).
        if (!getString(R.string.agent_auto_need_developer).equals(AutoSetup.statusText())) {
            AutoSetup.setStatus(getString(R.string.agent_auto_waiting_code), true);
        }
        startDiscovery();
        main.removeCallbacks(giveUp);
        main.postDelayed(giveUp, GIVE_UP_MS);
        main.removeCallbacks(poll);
        main.post(poll);
        return START_NOT_STICKY;
    }

    // ── 알림 ──

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, getString(R.string.agent_channel_autosetup), NotificationManager.IMPORTANCE_HIGH);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private Notification notification(String text, boolean askCode) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notification_normal)
                .setContentTitle(getString(R.string.agent_auto_title))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(false)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_STATUS);
        Intent open = new Intent(this, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        b.setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        if (askCode) {
            RemoteInput input = new RemoteInput.Builder(KEY_CODE).setLabel(getString(R.string.agent_auto_code_label)).build();
            Intent reply = new Intent(this, AutoSetupService.class).setAction(ACTION_CODE);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getService(this, 1, reply, flags);
            b.addAction(new Notification.Action.Builder(null, getString(R.string.agent_auto_code_action), pi).addRemoteInput(input).build());
        }
        Intent stop = new Intent(this, AutoSetupService.class).setAction(ACTION_STOP);
        b.addAction(new Notification.Action.Builder(null, getString(R.string.agent_auto_stop),
                PendingIntent.getService(this, 2, stop, PendingIntent.FLAG_IMMUTABLE)).build());
        return b.build();
    }

    private void show(String text, boolean askCode) {
        AutoSetup.setStatus(text, !finished);
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(text, askCode));
    }

    // ── 무선 디버깅 찾기(mDNS) ──

    private void startDiscovery() {
        if (nsd != null) return;
        nsd = getSystemService(NsdManager.class);
        pairingListener = listener(true);
        connectListener = listener(false);
        try {
            nsd.discoverServices(PAIRING_TYPE, NsdManager.PROTOCOL_DNS_SD, pairingListener);
            nsd.discoverServices(CONNECT_TYPE, NsdManager.PROTOCOL_DNS_SD, connectListener);
        } catch (Exception e) {
            Log.w(TAG, "discover failed: " + e);
        }
    }

    private NsdManager.DiscoveryListener listener(boolean pairing) {
        return new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "start discovery failed " + serviceType + " " + errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }

            @Override
            public void onDiscoveryStarted(String serviceType) {
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                Log.i(TAG, "found " + info.getServiceType() + " " + info.getServiceName());
                main.post(() -> {
                    resolveQueue.add(info);
                    resolveNext();
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                // 페어링 창을 닫으면 페어링 자리가 사라진다 — 숫자가 오면 다시 찾을 때까지 기다린다.
                if (pairing) pairingPort = -1;
            }
        };
    }

    @SuppressWarnings("deprecation")
    private void resolveNext() {
        if (resolving || nsd == null) return;
        final NsdServiceInfo info = resolveQueue.poll();
        if (info == null) return;
        resolving = true;
        final boolean pairing = info.getServiceType() != null && info.getServiceType().contains("pairing");
        try {
            nsd.resolveService(info, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo s, int errorCode) {
                    Log.i(TAG, "resolve failed " + s.getServiceType() + " " + s.getServiceName() + " " + errorCode);
                    main.post(() -> {
                        resolving = false;
                        resolveNext();
                    });
                }

                @Override
                public void onServiceResolved(NsdServiceInfo s) {
                    main.post(() -> {
                        resolving = false;
                        Log.i(TAG, "resolved " + s.getServiceType() + " " + s.getHost() + ":" + s.getPort());
                        if (isThisDevice(s.getHost())) {
                            if (pairing) {
                                boolean fresh = pairingPort != s.getPort();
                                pairingPort = s.getPort();
                                Log.i(TAG, "pairing port " + pairingPort);
                                // 페어링 창이 뜨면 화면 위에 알림을 다시 띄운다(헤드업) — 안드로이드 12 이상은 알림 칸을 끝까지
                                // 내리면 설정 앱이 페어링 창을 닫아 버려서, 떠 있는 알림에서 바로 [숫자 넣기]를 누르게(12-03 에뮬레이터 13).
                                if (fresh && !busy && !finished) show(getString(R.string.agent_auto_pairing_found), true);
                            } else {
                                connectPort = s.getPort();
                                Log.i(TAG, "connect port " + connectPort);
                                tryDirectOnce();
                            }
                        }
                        resolveNext();
                    });
                }
            });
        } catch (Exception e) {
            resolving = false;
            Log.w(TAG, "resolve failed: " + e);
        }
    }

    /** 같은 와이파이의 다른 기기 무선 디버깅은 빼고 이 기기 것만. */
    private static boolean isThisDevice(InetAddress host) {
        if (host == null) return true;
        if (host.isLoopbackAddress()) return true;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a.equals(host)) return true;
                }
            }
        } catch (Exception ignored) {
            // 모르면 받아 본다(연결이 안 되면 그만)
        }
        return false;
    }

    // ── 숫자 · 페어링 · 연결 ──

    /** 예전에 페어링해 둔 열쇠면 숫자 없이 바로 붙어 본다(한 번만). */
    private void tryDirectOnce() {
        if (triedDirect || busy || finished || connectPort <= 0) return;
        triedDirect = true;
        // 시험용(디버그판만): `adb shell setprop debug.agent.force_pair 1`이면 바로 붙기를 건너뛰고 숫자 페어링을 탄다 —
        // adb 인증이 꺼진 에뮬레이터는 페어링 없이 붙어 버려 페어링 길을 시험할 수 없어서(12-03).
        if (BuildConfig.DEBUG && "1".equals(debugProp("debug.agent.force_pair"))) {
            Log.i(TAG, "debug: skip direct connect (force pairing)");
            return;
        }
        busy = true;
        final int port = connectPort;
        worker.execute(() -> {
            try {
                AdbKey key = AdbKey.load(this);
                try (AdbShell shell = AdbShell.connect("127.0.0.1", port, key)) {
                    runSetup(shell);
                }
            } catch (AdbShell.NotPairedException e) {
                Log.i(TAG, "not paired yet — waiting for code");
                busy = false;
            } catch (Throwable e) {
                // Error(NoSuchMethodError 등)까지 받는다 — 일꾼 스레드에서 새면 앱 전체가 죽는다(12-03 안드로이드 11 에뮬레이터).
                Log.w(TAG, "direct connect failed: " + e);
                busy = false;
            }
        });
    }

    private static String debugProp(String name) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", name});
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                return line == null ? "" : line.trim();
            }
        } catch (Exception e) {
            return "";
        }
    }

    private void onCode(String raw) {
        final String code = raw.replaceAll("\\D", "");
        if (finished) return;
        if (code.length() != 6) {
            show(getString(R.string.agent_auto_code_bad), true);
            return;
        }
        if (busy) {
            show(getString(R.string.agent_auto_busy), false);
            return;
        }
        busy = true;
        show(getString(R.string.agent_auto_pairing), false);
        report("pairing", null);
        worker.execute(() -> {
            try {
                // 페어링 자리를 아직 못 찾았으면 잠깐 기다린다(창을 막 띄웠을 때).
                for (int i = 0; i < 20 && pairingPort <= 0; i++) Thread.sleep(500);
                if (pairingPort <= 0) {
                    busy = false;
                    report("no_pairing", null);
                    main.post(() -> show(getString(R.string.agent_auto_no_pairing), true));
                    return;
                }
                AdbKey key = AdbKey.load(this);
                String name = BuildConfig.ADB_KEY_NAME.replaceAll("[^A-Za-z0-9._-]", "") + "@" + Build.MODEL.replaceAll("[^A-Za-z0-9._-]", "");
                // 디버그판 시험: `setprop debug.agent.pair_bc 1`이면 안드로이드 12 이상에서도 BouncyCastle 길(안드로이드 11 길)로.
                boolean forceBc = BuildConfig.DEBUG && "1".equals(debugProp("debug.agent.pair_bc"));
                AdbPairing.pair("127.0.0.1", pairingPort, code, key, name, forceBc);
                main.post(() -> show(getString(R.string.agent_auto_connecting), false));
                // 페어링이 끝나면 연결 자리(무선 디버깅 켜져 있는 동안 늘 있음)로 붙는다. mDNS로 몇 초 기다려 보고, 안 보이면
                // 이 기기 안 포트를 훑어 찾는다(mdnsd가 한 번 내려갔다 뜨면 연결 자리 알림이 사라진다 · 12-03 에뮬레이터 13).
                // 디버그판 시험: `setprop debug.agent.force_scan 1`이면 mDNS 연결 자리를 무시하고 훑기 길을 탄다.
                boolean forceScan = BuildConfig.DEBUG && "1".equals(debugProp("debug.agent.force_scan"));
                if (!forceScan) for (int i = 0; i < 12 && connectPort <= 0; i++) Thread.sleep(500);
                int port = forceScan ? -1 : connectPort;
                if (port <= 0) {
                    Log.i(TAG, "no connect port via mDNS — scanning");
                    long t0 = System.currentTimeMillis();
                    port = AdbPortScan.findTlsPort(30_000);
                    Log.i(TAG, "scan result " + port + " in " + (System.currentTimeMillis() - t0) + "ms");
                }
                if (port <= 0) throw new java.io.IOException("no connect port");
                AdbShell shell = null;
                for (int attempt = 0; attempt < 5 && shell == null; attempt++) {
                    try {
                        shell = AdbShell.connect("127.0.0.1", port, key);
                    } catch (AdbShell.NotPairedException e) {
                        // adbd가 새 열쇠를 읽는 데 잠깐 걸린다
                        Thread.sleep(1000);
                    }
                }
                if (shell == null) throw new java.io.IOException("paired but connect refused");
                try (AdbShell s = shell) {
                    runSetup(s);
                }
            } catch (AdbPairing.WrongCodeException e) {
                Log.w(TAG, "wrong code: " + e.getMessage());
                busy = false;
                report("wrong_code", null);
                main.post(() -> show(getString(R.string.agent_auto_code_wrong), true));
            } catch (Throwable e) {
                Log.w(TAG, "auto setup failed: " + e);
                busy = false;
                report("failed", String.valueOf(e.getMessage()));
                main.post(() -> show(getString(R.string.agent_auto_failed, String.valueOf(e.getMessage())), true));
            }
        });
    }

    // ── CRM 묻기 ──

    /** 단계가 바뀌면 바로 알린다(3초를 기다리지 않음 · 끝 · 멈춤도 이 길로 마지막 한 번). */
    private void report(String state, String message) {
        crmState = state;
        crmMessage = message;
        send(state, message, false);
    }

    /** 3초마다 — 앞 묻기가 아직 안 끝났으면 건너뛴다. */
    private void pollCrm() {
        if (!pollInFlight.compareAndSet(false, true)) return;
        send(crmState, crmMessage, true);
    }

    private void send(final String state, final String message, final boolean fromPoll) {
        if (crmOff || !Agent.isProvisioned(this)) {
            if (fromPoll) pollInFlight.set(false);
            return;
        }
        final String provision = Agent.getDeviceId(this) + "." + Agent.getDeviceSecret(this);
        try {
            net.execute(() -> {
                try {
                    String code = CrmApi.setupPoll(provision, state, message);
                    if (code != null) {
                        Log.i(TAG, "pairing code from CRM");
                        main.post(() -> onCode(code));
                    }
                } catch (CrmApi.ApiException e) {
                    if (e.status == 401) crmOff = true;
                    Log.i(TAG, "crm setup poll: " + e.status + " " + e.getMessage());
                } catch (Throwable e) {
                    // 인터넷이 잠깐 끊겨도 다음 번에 다시 묻는다.
                    Log.i(TAG, "crm setup poll failed: " + e);
                } finally {
                    if (fromPoll) pollInFlight.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            if (fromPoll) pollInFlight.set(false);
        }
    }

    /** USB 세팅([키오스크 세팅] kiosk-setup-client.tsx)과 같은 권한을 넣고 무선 디버깅을 끈다. */
    private void runSetup(AdbShell shell) throws Exception {
        main.post(() -> show(getString(R.string.agent_auto_granting), false));
        report("granting", null);
        String pkg = getPackageName();
        log(shell.run("pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS"));
        if (Build.VERSION.SDK_INT >= 33) log(shell.run("pm grant " + pkg + " android.permission.POST_NOTIFICATIONS"));
        log(shell.run("appops set " + pkg + " PROJECT_MEDIA allow"));
        log(shell.run("appops set " + pkg + " SYSTEM_ALERT_WINDOW allow"));
        log(shell.run("dumpsys deviceidle whitelist +" + pkg));
        // 접근성 — 다른 앱 항목은 그대로 두고 우리 것만 더한다(USB 세팅과 같은 모양).
        String flat = A11y.component(this).flattenToString();
        String cur = shell.run("settings get secure enabled_accessibility_services").trim();
        StringBuilder list = new StringBuilder();
        if (!TextUtils.isEmpty(cur) && !"null".equals(cur)) {
            for (String part : cur.split(":")) {
                String p = part.trim();
                if (p.isEmpty() || p.equals(flat)) continue;
                if (list.length() > 0) list.append(':');
                list.append(p);
            }
        }
        if (list.length() > 0) list.append(':');
        list.append(flat);
        log(shell.run("settings put secure enabled_accessibility_services '" + list + "'"));
        log(shell.run("settings put secure accessibility_enabled 1"));

        // 확인 — 화면 보내기 미리 허용(appop)이 들어갔는지.
        boolean appop = false;
        for (int i = 0; i < 10 && !appop; i++) {
            appop = "appop".equals(A11y.captureMode(this));
            if (!appop) Thread.sleep(300);
        }
        // 끝 — 무선 디버깅 끄기(이 연결도 같이 끊긴다).
        try {
            shell.run("settings put global adb_wifi_enabled 0");
        } catch (Exception ignored) {
            // 끄면서 끊기면 정상
        }
        final boolean ok = appop;
        main.post(() -> {
            // 새 권한을 CRM에 알리려고 대기 연결을 다시 맺는다(중계기 hello에 capture · a11y가 실린다).
            if (Agent.isProvisioned(this)) {
                AgentService.stop(this);
                main.postDelayed(() -> AgentService.startIfProvisioned(this, "autosetup"), 1500);
            }
            finish(getString(ok ? R.string.agent_auto_done : R.string.agent_auto_done_partial), true);
            // 다른 앱 위(SYSTEM_ALERT_WINDOW)가 들어갔으니 상태 화면을 앞으로 띄울 수 있다.
            try {
                startActivity(new Intent(this, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            } catch (Exception ignored) {
                // 못 띄우면 알림을 눌러 연다
            }
        });
    }

    private static void log(String out) {
        String o = out == null ? "" : out.trim();
        if (!o.isEmpty()) Log.i(TAG, "shell: " + (o.length() > 200 ? o.substring(0, 200) : o));
    }

    private void finish(String text, boolean success) {
        if (finished) return;
        finished = true;
        main.removeCallbacks(giveUp);
        main.removeCallbacks(poll);
        report(success ? "done" : "stopped", null);
        AutoSetup.setStatus(text, false);
        stopDiscovery();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        // 끝 알림은 몇 초 남긴다(닫아도 됨).
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notification_normal).setContentTitle(getString(R.string.agent_auto_title)).setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
                .setTimeoutAfter(success ? 60_000 : 180_000);
        nm.notify(NOTIFICATION_ID + 1, b.build());
        stopSelf();
    }

    private void stopDiscovery() {
        if (nsd == null) return;
        try { nsd.stopServiceDiscovery(pairingListener); } catch (Exception ignored) {}
        try { nsd.stopServiceDiscovery(connectListener); } catch (Exception ignored) {}
        nsd = null;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(giveUp);
        main.removeCallbacks(poll);
        stopDiscovery();
        worker.shutdownNow();
        // 마지막 단계(끝 · 멈춤) 알림은 보내고 닫는다.
        net.shutdown();
        if (!finished) AutoSetup.setStatus(null, false);
        super.onDestroy();
    }
}
