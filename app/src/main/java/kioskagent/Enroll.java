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

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;

/**
 * 원격 등록(2026-12-03) — 등록 안 된 앱이 스스로 등록한다.
 * <ol>
 *   <li>CRM에서 숫자 6자리 · 비밀 표를 받아 화면에 숫자를 띄운다(10분 · 앱을 껐다 켜도 같은 숫자).</li>
 *   <li>직원이 CRM의 등록 화면에 그 숫자를 넣고 가게 · 위치를 고른다.</li>
 *   <li>2초마다 묻다가 승인을 보면 장비 · 기기 비밀(provision)을 받아 USB 세팅과 똑같이 저장하고 중계기에 붙는다.</li>
 * </ol>
 * {@link #step(Context)}를 화면이 뒤 스레드에서 되풀이해 부른다(화면이 떠 있는 동안만 — 키오스크에 원격으로 들어간 직원이 띄워 둔다).
 */
final class Enroll {

    private static final String TAG = "KioskEnroll";
    private static final String PREFS = "enroll";
    private static final String KEY_CODE = "code";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_EXPIRES = "expires_at";

    enum Phase { STARTING, WAITING, APPROVED, DONE, ERROR }

    /** 화면에 보일 지금 상태(한 덩어리로 바꿔 끼운다). */
    static final class State {
        final Phase phase;
        final String code;
        final long expiresAt;
        final String message;
        final String storeName;

        State(Phase phase, String code, long expiresAt, String message, String storeName) {
            this.phase = phase;
            this.code = code;
            this.expiresAt = expiresAt;
            this.message = message;
            this.storeName = storeName;
        }
    }

    static volatile State state = new State(Phase.STARTING, null, 0, null, null);

    private Enroll() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String hostName() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (!maker.isEmpty() && model.toLowerCase().startsWith(maker.toLowerCase())) return model;
        return (maker + " " + model).trim();
    }

    /**
     * 한 걸음 — 숫자가 없으면 받고, 있으면 승인됐는지 묻고, 승인되면 등록을 받아 간다.
     * @return 다음 걸음까지 기다릴 밀리초. 등록이 끝났으면 -1.
     */
    static long step(Context c) {
        if (Agent.isProvisioned(c)) return -1;
        SharedPreferences p = prefs(c);
        String token = p.getString(KEY_TOKEN, null);
        String code = p.getString(KEY_CODE, null);
        long expiresAt = p.getLong(KEY_EXPIRES, 0);
        long now = System.currentTimeMillis();
        try {
            // 숫자가 없거나 곧 끝나면 새로 받는다(끝나기 20초 전 — 직원이 넣는 사이 바뀌지 않게 넉넉히).
            if (token == null || code == null || expiresAt - now < 20_000) {
                state = new State(Phase.STARTING, null, 0, null, null);
                JSONObject r = CrmApi.startPairing(hostName());
                code = r.getString("code");
                token = r.getString("token");
                // 기기 시계가 틀려도 남은 시간은 맞게 — 서버 끝나는 때 대신 지금부터 10분으로 센다.
                expiresAt = System.currentTimeMillis() + 10 * 60_000L;
                p.edit().putString(KEY_CODE, code).putString(KEY_TOKEN, token).putLong(KEY_EXPIRES, expiresAt).commit();
                state = new State(Phase.WAITING, code, expiresAt, null, null);
                return 2000;
            }
            JSONObject s = CrmApi.pairingState(token);
            String st = s.optString("state", "");
            switch (st) {
                case "approved":
                case "done": {
                    state = new State(Phase.APPROVED, code, expiresAt, null, s.optString("storeName", null));
                    JSONObject r = CrmApi.redeem(token, hostName());
                    String provision = r.optString("provision", "");
                    int dot = provision.indexOf('.');
                    String deviceId = dot > 0 ? provision.substring(0, dot) : null;
                    String secret = dot > 0 ? provision.substring(dot + 1) : null;
                    if (!Agent.isSafeToken(deviceId, 8, 64) || !Agent.isSafeToken(secret, 32, 128)) {
                        throw new IOException("등록 정보 모양이 이상합니다");
                    }
                    AgentService.stop(c);
                    Agent.saveCredentials(c, deviceId, secret);
                    String deviceName = r.optString("deviceName", "");
                    if (!deviceName.isEmpty()) Agent.setLabel(c, deviceName);
                    clear(c);
                    String storeName = r.optString("storeName", null);
                    state = new State(Phase.DONE, code, expiresAt, null, storeName);
                    try {
                        AgentService.startIfProvisioned(c, "enroll");
                    } catch (Exception e) {
                        // 화면이 떠 있으니 보통 켜진다 — 못 켜면 다음 onResume이 켠다.
                        Log.w(TAG, "start after enroll failed: " + e);
                    }
                    return -1;
                }
                case "expired":
                    clear(c);
                    return 0;
                default:
                    state = new State(Phase.WAITING, code, expiresAt, null, null);
                    return 2000;
            }
        } catch (CrmApi.ApiException e) {
            Log.w(TAG, "api " + e.status + ": " + e.getMessage());
            if (e.status == 401 || e.status == 410 || (e.status == 409 && token != null && e.getMessage() != null && e.getMessage().contains("마쳤"))) {
                // 표를 서버가 모름 · 장비가 지워짐 · 이미 끝난 줄 — 새 숫자부터.
                clear(c);
                state = new State(Phase.ERROR, null, 0, e.getMessage(), null);
                return 3000;
            }
            State prev = state;
            state = new State(Phase.ERROR, prev.code, prev.expiresAt, e.getMessage(), prev.storeName);
            return e.status == 429 ? 60_000 : e.status == 503 ? 30_000 : 5000;
        } catch (Exception e) {
            Log.w(TAG, "step failed: " + e);
            State prev = state;
            state = new State(Phase.ERROR, prev.code, prev.expiresAt, null, prev.storeName);
            return 5000;
        }
    }

    static void clear(Context c) {
        prefs(c).edit().clear().commit();
    }
}
