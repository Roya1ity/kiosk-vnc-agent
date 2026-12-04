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

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import net.christianbeier.droidvnc_ng.R;

/**
 * [자동 설정] — 브라우저로 깐 앱이 USB 세팅과 같은 권한을 스스로 넣는다(2026-12-03 · 원격 등록).
 * 안드로이드 11부터 있는 무선 디버깅에 이 기기 자신이 붙는다: 직원(원격 프로그램으로 들어온)이 개발자 옵션 › 무선 디버깅 ›
 * 「페어링 코드로 기기 페어링」을 띄우고, 거기 뜬 숫자를 이 앱 알림 칸에 넣으면 {@link AutoSetupService}가 페어링 → 연결 →
 * 권한(설정 쓰기 · 화면 보내기 · 다른 앱 위 · 절전 제외 · 접근성) → 무선 디버깅 끄기까지 한다. 한 번 넣은 권한은 재부팅해도 남는다.
 */
public final class AutoSetup {

    private static volatile String status;
    private static volatile boolean running;

    private AutoSetup() {}

    public static boolean isRunning() {
        return running;
    }

    /** 화면 [자동 설정] 밑에 보일 지금 상태. 없으면 null(기본 안내). */
    public static String statusText() {
        return status;
    }

    static void setStatus(String s, boolean isRunning) {
        status = s;
        running = isRunning;
    }

    public static void begin(Activity a) {
        if (Build.VERSION.SDK_INT < 30) {
            setStatus(a.getString(R.string.agent_setup_auto_unsupported), false);
            return;
        }
        // 등록된 기기는 숫자를 PC CRM에서도 받으니(12-03) 알림이 꺼져 있어도 이어 간다 — 알림 권한은 [자동 설정]이 같이 넣는다.
        if (Build.VERSION.SDK_INT >= 33 && !Agent.isProvisioned(a)
                && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // 등록 전엔 숫자를 알림 칸에만 넣는다 — 알림이 꺼져 있으면 넣을 곳이 없다.
            if (a.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
            } else {
                a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
                try {
                    a.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName()));
                } catch (Exception ignored) {
                    // 요청 창으로 충분
                }
            }
            setStatus(a.getString(R.string.agent_auto_need_notifications), false);
            return;
        }
        if (!onWifi(a)) {
            setStatus(a.getString(R.string.agent_auto_need_wifi), false);
            return;
        }
        // 이미 도는 중이면(숫자를 기다리거나 페어링하는 중) 서비스는 그대로 두고 설정 화면만 다시 연다 —
        // 직원이 설정을 벗어났다가 다시 눌러도 이어지게(12-03 에뮬레이터 시험에서 단추가 잠겨 막혔다).
        if (!running) {
            setStatus(a.getString(R.string.agent_auto_waiting_code), true);
            ContextCompat.startForegroundService(a, new Intent(a, AutoSetupService.class).setAction(AutoSetupService.ACTION_START));
        }

        boolean devOn = Settings.Global.getInt(a.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        try {
            if (devOn) {
                // 처음엔 개발자 옵션이 꺼져 있었으면 그 안내를 숫자 안내로 되돌린다(페어링 중 글자는 건드리지 않음).
                String needDev = a.getString(R.string.agent_auto_need_developer);
                if (needDev.equals(status)) setStatus(a.getString(R.string.agent_auto_waiting_code), true);
                Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                // 설정 앱이 그 줄(무선 디버깅)을 눈에 띄게 한다(지원하는 기기만).
                i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
                // 안드로이드 11 설정 앱은 묶음(:settings:show_fragment_args) 안의 값을 보고 그 줄까지 내려가 깜빡인다(12-03 에뮬레이터 확인).
                android.os.Bundle args = new android.os.Bundle();
                args.putString(":settings:fragment_args_key", "toggle_adb_wireless");
                i.putExtra(":settings:show_fragment_args", args);
                a.startActivity(i);
            } else {
                setStatus(a.getString(R.string.agent_auto_need_developer), true);
                a.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
            }
        } catch (Exception e) {
            a.startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    /** 무선 디버깅은 와이파이에서만 켜진다. */
    static boolean onWifi(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        if (cm == null) return true;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
        }
        return false;
    }

    @SuppressWarnings("unused")
    static Uri packageUri(Context c) {
        return Uri.parse("package:" + c.getPackageName());
    }
}
