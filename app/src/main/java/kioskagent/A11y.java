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
import android.app.AppOpsManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import net.christianbeier.droidvnc_ng.InputService;

/**
 * 조작(접근성) · 화면(팝업 없는 화면 공유) · 절전 제외 상태 확인과,
 * 접근성이 꺼졌을 때 스스로 다시 켜기(WRITE_SECURE_SETTINGS — 세팅 때 adb로 받음).
 */
public final class A11y {

    private static final String TAG = "KioskA11y";

    private A11y() {}

    public static ComponentName component(Context c) {
        return new ComponentName(c, InputService.class);
    }

    public static boolean canWriteSecureSettings(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** 설정에 우리 접근성 서비스가 켜져 있다고 적혀 있는지. */
    public static boolean isEnabledInSettings(Context c) {
        ContentResolver cr = c.getContentResolver();
        if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false;
        return containsComponent(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), component(c));
    }

    private static boolean containsComponent(String list, ComponentName cn) {
        if (TextUtils.isEmpty(list)) return false;
        for (String part : list.split(":")) {
            ComponentName other = ComponentName.unflattenFromString(part.trim());
            if (cn.equals(other)) return true;
        }
        return false;
    }

    /**
     * 접근성이 붙어 있지 않으면 설정에 다시 적는다(다른 앱 접근성 항목은 그대로 둔다).
     * forceToggle이면 우리 항목을 뺐다가 다시 넣는다 — 「켜짐」으로 적혀 있는데 시스템이 묶지 않았을 때.
     * @return 지금 붙어 있으면 true(다시 적었으면 붙는 데 1에서 2초 걸린다)
     */
    public static boolean ensure(Context c, boolean forceToggle) {
        if (InputService.isConnected()) return true;
        if (!canWriteSecureSettings(c)) {
            Log.w(TAG, "ensure: not connected and no WRITE_SECURE_SETTINGS");
            return false;
        }
        try {
            ContentResolver cr = c.getContentResolver();
            ComponentName cn = component(c);
            String flat = cn.flattenToString();
            String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            StringBuilder others = new StringBuilder();
            if (!TextUtils.isEmpty(cur)) {
                for (String part : cur.split(":")) {
                    String p = part.trim();
                    if (p.isEmpty()) continue;
                    if (cn.equals(ComponentName.unflattenFromString(p))) continue;
                    if (others.length() > 0) others.append(':');
                    others.append(p);
                }
            }
            boolean present = containsComponent(cur, cn);
            if (present && forceToggle) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.length() == 0 ? null : others.toString());
                present = false;
            }
            if (!present) {
                String next = others.length() == 0 ? flat : others + ":" + flat;
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
                Log.i(TAG, "ensure: re-enabled accessibility entry");
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
        } catch (Exception e) {
            Log.e(TAG, "ensure: failed", e);
        }
        return InputService.isConnected();
    }

    /** 접근성이 붙을 때까지 기다린다(최대 timeoutMs). */
    public static boolean waitConnected(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (InputService.isConnected()) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) { return InputService.isConnected(); }
        }
        return InputService.isConnected();
    }

    /** 화면 공유가 팝업 없이 허용돼 있는지(PROJECT_MEDIA 앱 권한). */
    public static boolean isProjectMediaAllowed(Context c) {
        try {
            AppOpsManager ops = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            return ops.checkOpNoThrow("android:project_media", Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    /** "appop"(팝업 없이 화면 공유) · "a11y"(접근성 화면 찍기 · 느림) · "none" */
    public static String captureMode(Context c) {
        if (isProjectMediaAllowed(c)) return "appop";
        if (Build.VERSION.SDK_INT >= 30 && InputService.isConnected()) return "a11y";
        return "none";
    }

    public static boolean isIgnoringBattery(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
    }
}
