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

/**
 * 등록 정보(기기 번호 · 기기 비밀)와 화면에 보일 상태를 한 곳에 둔다.
 * 기기 비밀은 앱 전용 저장소에만 둔다(백업 끔 · allowBackup=false).
 */
public final class Agent {

    private static final String PREFS = "agent";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_DEVICE_SECRET = "device_secret";
    private static final String KEY_LABEL = "label";

    // 화면(StatusActivity)에 보일 상태 — AgentService가 바꾼다
    public enum Link { STOPPED, CONNECTING, CONNECTED, OFFLINE }
    public static volatile Link link = Link.STOPPED;
    public static volatile String lastError = null;
    public static volatile String sessionId = null;
    public static volatile long sessionSince = 0;

    private Agent() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isProvisioned(Context c) {
        return getDeviceId(c) != null && getDeviceSecret(c) != null;
    }

    public static String getDeviceId(Context c) {
        return prefs(c).getString(KEY_DEVICE_ID, null);
    }

    public static String getDeviceSecret(Context c) {
        return prefs(c).getString(KEY_DEVICE_SECRET, null);
    }

    /** 가게 이름 같은 표시용 글자(중계기가 알려 줌). 없으면 null. */
    public static String getLabel(Context c) {
        return prefs(c).getString(KEY_LABEL, null);
    }

    public static void setLabel(Context c, String label) {
        prefs(c).edit().putString(KEY_LABEL, label).apply();
    }

    public static void saveCredentials(Context c, String deviceId, String secret) {
        prefs(c).edit()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_DEVICE_SECRET, secret)
                .remove(KEY_LABEL)
                .commit();
    }

    public static void clearCredentials(Context c) {
        prefs(c).edit().clear().commit();
    }

    /** 기기 번호·비밀에 쓸 수 있는 글자인지(영문 · 숫자 · - _ 만, 길이 제한). */
    public static boolean isSafeToken(String s, int min, int max) {
        if (s == null || s.length() < min || s.length() > max) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '-' || ch == '_';
            if (!ok) return false;
        }
        return true;
    }
}
