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

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import net.christianbeier.droidvnc_ng.BuildConfig;
import net.christianbeier.droidvnc_ng.InputService;

/**
 * 세팅 프로그램(adb)이 부르는 등록 통로. adb 셸(uid 2000) · 루트 · 이 앱만 부를 수 있다. 아래 {패키지} = 설치 패키지 이름(applicationId).
 *
 *   adb shell content call --uri content://{패키지}.provision --method set --arg 기기번호.기기비밀
 *   adb shell content call --uri content://{패키지}.provision --method status
 *   adb shell content call --uri content://{패키지}.provision --method clear
 *
 * 다른 앱이 부르면 SecurityException. 기기 비밀은 USB 선으로만 지나간다.
 */
public class ProvisionProvider extends ContentProvider {

    private static final String TAG = "KioskProvision";
    private static final int SHELL_UID = 2000;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        if (uid != SHELL_UID && uid != 0 && uid != Process.myUid()) {
            Log.w(TAG, "call from uid " + uid + " refused");
            throw new SecurityException("not allowed");
        }
        Bundle out = new Bundle();
        switch (method) {
            case "set": {
                String deviceId = null, secret = null;
                if (arg != null) {
                    int dot = arg.indexOf('.');
                    if (dot > 0) {
                        deviceId = arg.substring(0, dot);
                        secret = arg.substring(dot + 1);
                    }
                }
                if (!Agent.isSafeToken(deviceId, 8, 64) || !Agent.isSafeToken(secret, 32, 128)) {
                    out.putBoolean("ok", false);
                    out.putString("error", "bad_format");
                    return out;
                }
                AgentService.stop(getContext());
                Agent.saveCredentials(getContext(), deviceId, secret);
                boolean started = true;
                try {
                    AgentService.startIfProvisioned(getContext(), "provision");
                } catch (Exception e) {
                    // 안드로이드 12+에서 뒤에서 서비스를 못 켜면 세팅 프로그램이 상태 화면을 연다(그때 켜진다)
                    Log.w(TAG, "start after provision failed: " + e);
                    started = false;
                }
                out.putBoolean("ok", true);
                out.putBoolean("started", started);
                return out;
            }
            case "clear": {
                AgentService.stop(getContext());
                Agent.clearCredentials(getContext());
                out.putBoolean("ok", true);
                return out;
            }
            case "status": {
                out.putBoolean("ok", true);
                out.putString("app", BuildConfig.VERSION_NAME);
                out.putBoolean("provisioned", Agent.isProvisioned(getContext()));
                String id = Agent.getDeviceId(getContext());
                out.putString("device", id == null ? "" : id);
                out.putString("link", Agent.link.name());
                out.putString("error", Agent.lastError == null ? "" : Agent.lastError);
                out.putBoolean("a11y", InputService.isConnected());
                out.putBoolean("a11ySetting", A11y.isEnabledInSettings(getContext()));
                out.putBoolean("a11yHeal", A11y.canWriteSecureSettings(getContext()));
                out.putString("capture", A11y.captureMode(getContext()));
                out.putBoolean("battery", A11y.isIgnoringBattery(getContext()));
                out.putString("session", Agent.sessionId == null ? "" : Agent.sessionId);
                return out;
            }
            case "start": {
                AgentService.startIfProvisioned(getContext(), "adb");
                out.putBoolean("ok", true);
                return out;
            }
            default:
                out.putBoolean("ok", false);
                out.putString("error", "unknown_method");
                return out;
        }
    }

    // 표 조회는 쓰지 않는다
    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
