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
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import net.christianbeier.droidvnc_ng.BuildConfig;
import net.christianbeier.droidvnc_ng.InputService;
import net.christianbeier.droidvnc_ng.MainService;
import net.christianbeier.droidvnc_ng.R;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 앱을 열면 보이는 상태 화면. 매장 사람이 열어도 바꿀 게 없다.
 * 2026-12-03 원격 등록 — 등록 안 된 앱은 맨 위에 숫자 6자리를 크게 띄우고 스스로 등록을 받아 간다({@link Enroll}).
 * 등록됐는데 권한이 덜 들어갔으면(브라우저로 깐 앱) [자동 설정](무선 디버깅으로 스스로 · {@link AutoSetup}) · [간단 설정](접근성 · 절전 제외)을 보인다.
 * USB 세팅으로 깐 앱은 권한이 다 들어가 있어 이 칸이 안 보인다.
 */
public class StatusActivity extends AppCompatActivity {

    private static final int OK = Color.rgb(0x1b, 0x7f, 0x3b);
    private static final int WARN = Color.rgb(0xb2, 0x5e, 0x00);
    private static final int BAD = Color.rgb(0xb3, 0x26, 0x1e);
    private static final int BRAND = Color.rgb(0x10, 0x50, 0xa0);
    private static final int MUTED = Color.rgb(0x55, 0x5f, 0x6b);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView vReg, vLink, vSession, vInput, vCapture, vBattery;
    private LinearLayout enrollBox, setupBox;
    private TextView vCode, vCodeStatus, vSetupHint, vAutoHint;
    private Button bAuto, bSimple;

    private volatile Thread enrollThread;
    private boolean doneFoldScheduled;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = dp(24);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView sub = new TextView(this);
        sub.setText(R.string.agent_status_hint);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        sub.setPadding(0, dp(8), 0, dp(16));
        col.addView(sub);

        // ── 등록 숫자(등록 안 됐을 때만) ──
        enrollBox = box(col, BRAND);
        TextView codeLabel = text(enrollBox, getString(R.string.agent_enroll_label), 16, true, BRAND);
        codeLabel.setPadding(0, 0, 0, dp(4));
        vCode = text(enrollBox, "", 56, true, Color.BLACK);
        vCode.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        vCode.setLetterSpacing(0.08f);
        vCodeStatus = text(enrollBox, "", 15, true, MUTED);
        vCodeStatus.setPadding(0, dp(4), 0, dp(10));
        text(enrollBox, getString(R.string.agent_enroll_hint), 15, false, MUTED);

        // ── 권한 설정(등록됐는데 덜 들어갔을 때만) ──
        setupBox = box(col, WARN);
        text(setupBox, getString(R.string.agent_setup_title), 18, true, Color.BLACK);
        vSetupHint = text(setupBox, getString(R.string.agent_setup_hint), 15, false, MUTED);
        vSetupHint.setPadding(0, dp(4), 0, dp(10));
        bAuto = button(setupBox, getString(R.string.agent_setup_auto), true);
        bAuto.setOnClickListener(v -> AutoSetup.begin(this));
        vAutoHint = text(setupBox, getString(R.string.agent_setup_auto_hint), 14, false, MUTED);
        vAutoHint.setPadding(0, dp(4), 0, dp(12));
        bSimple = button(setupBox, getString(R.string.agent_setup_simple), false);
        bSimple.setOnClickListener(v -> simpleSetup());
        TextView simpleHint = text(setupBox, getString(Build.VERSION.SDK_INT >= 33 ? R.string.agent_setup_simple_hint_13 : R.string.agent_setup_simple_hint), 14, false, MUTED);
        simpleHint.setPadding(0, dp(4), 0, 0);

        vReg = row(col, R.string.agent_row_registration);
        vLink = row(col, R.string.agent_row_link);
        vSession = row(col, R.string.agent_row_session);
        vInput = row(col, R.string.agent_row_input);
        vCapture = row(col, R.string.agent_row_capture);
        vBattery = row(col, R.string.agent_row_battery);
        TextView vVer = row(col, R.string.agent_row_version);
        vVer.setText(getString(R.string.agent_version_value, BuildConfig.VERSION_NAME, BuildConfig.UPSTREAM_VERSION));

        Button lic = new Button(this);
        lic.setText(R.string.agent_license_title);
        lic.setAllCaps(false);
        lic.setOnClickListener(v -> startActivity(new Intent(this, LicenseActivity.class)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(24);
        col.addView(lic, lp);

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        setContentView(sv);

        // 알림(13+) — 원격 대기 알림 · [자동 설정]의 페어링 숫자 칸이 알림에 뜬다.
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Agent.isProvisioned(this) && !AgentService.isRunning()) {
            AgentService.startIfProvisioned(this, "ui");
        }
        startEnrollLoop();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        stopEnrollLoop();
    }

    /** 등록 안 됐으면 뒤 스레드에서 숫자 받기 · 승인 묻기 · 받아 가기를 되풀이한다(화면이 떠 있는 동안만). */
    private void startEnrollLoop() {
        if (Agent.isProvisioned(this) || enrollThread != null) return;
        final android.content.Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                long wait = Enroll.step(app);
                handler.post(this::refresh);
                if (wait < 0) break;
                try {
                    Thread.sleep(Math.max(500, wait));
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "agent-enroll");
        t.setDaemon(true);
        enrollThread = t;
        t.start();
    }

    private void stopEnrollLoop() {
        Thread t = enrollThread;
        enrollThread = null;
        if (t != null) t.interrupt();
    }

    /** [간단 설정] — 절전 제외부터 묻고, 그다음 접근성 설정 화면. 접근성만 켜면 화면은 접근성으로 찍는다(느림 · 11 이상). */
    @SuppressLint("BatteryLife")
    private void simpleSetup() {
        try {
            if (!A11y.isIgnoringBattery(this)) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
        } catch (Exception ignored) {
            // 막힌 기기 — 접근성으로 넘어간다
        }
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void refresh() {
        boolean provisioned = Agent.isProvisioned(this);
        if (provisioned) {
            String label = Agent.getLabel(this);
            String id = Agent.getDeviceId(this);
            String shortId = id == null ? "" : id.substring(Math.max(0, id.length() - 6));
            set(vReg, getString(R.string.agent_reg_done, label != null && !label.isEmpty() ? label : shortId), OK);
        } else {
            set(vReg, getString(R.string.agent_reg_none), BAD);
        }
        refreshEnroll(provisioned);

        switch (Agent.link) {
            case CONNECTED: set(vLink, getString(R.string.agent_link_connected), OK); break;
            case CONNECTING: set(vLink, getString(R.string.agent_link_connecting), WARN); break;
            case OFFLINE: set(vLink, getString(R.string.agent_link_offline), BAD); break;
            default: set(vLink, getString(R.string.agent_link_stopped), BAD);
        }

        if (Agent.sessionId != null && MainService.isServerActive()) {
            String since = new SimpleDateFormat("HH:mm", Locale.KOREA).format(new Date(Agent.sessionSince));
            set(vSession, getString(R.string.agent_session_active, since), WARN);
        } else {
            set(vSession, getString(R.string.agent_session_idle), OK);
        }

        boolean input = InputService.isConnected();
        if (input) set(vInput, getString(R.string.agent_input_on), OK);
        else set(vInput, getString(R.string.agent_input_off), BAD);

        String capture = A11y.captureMode(this);
        switch (capture) {
            case "appop": set(vCapture, getString(R.string.agent_capture_appop), OK); break;
            case "a11y": set(vCapture, getString(R.string.agent_capture_a11y), WARN); break;
            default: set(vCapture, getString(R.string.agent_capture_none), BAD);
        }

        boolean battery = A11y.isIgnoringBattery(this);
        if (battery) set(vBattery, getString(R.string.agent_battery_on), OK);
        else set(vBattery, getString(R.string.agent_battery_off), WARN);

        // 권한 칸 — 등록됐고 셋 중 하나라도 덜 됐으면. 자동 설정이 도는 중이면 그 상태를 보인다.
        boolean complete = "appop".equals(capture) && input && battery;
        setupBox.setVisibility(provisioned && (!complete || AutoSetup.isRunning()) ? View.VISIBLE : View.GONE);
        boolean autoPossible = Build.VERSION.SDK_INT >= 30;
        // 도는 중에도 눌린다 — 그땐 설정 화면(무선 디버깅)만 다시 연다(AutoSetup.begin).
        bAuto.setEnabled(autoPossible);
        String autoStatus = AutoSetup.statusText();
        if (!autoPossible) vAutoHint.setText(R.string.agent_setup_auto_unsupported);
        else if (autoStatus != null) vAutoHint.setText(autoStatus);
        else vAutoHint.setText(R.string.agent_setup_auto_hint);
    }

    private void refreshEnroll(boolean provisioned) {
        Enroll.State s = Enroll.state;
        if (provisioned && s.phase != Enroll.Phase.DONE) {
            enrollBox.setVisibility(View.GONE);
            return;
        }
        enrollBox.setVisibility(View.VISIBLE);
        if (s.phase == Enroll.Phase.DONE) {
            vCode.setText("✓");
            vCode.setTextColor(OK);
            set(vCodeStatus, getString(R.string.agent_enroll_done, s.storeName == null ? "" : s.storeName), OK);
            // 끝난 뒤 몇 초 보이고 접는다(다음 화면 갱신에서 등록됨 줄이 이어받는다).
            if (!doneFoldScheduled) {
                doneFoldScheduled = true;
                handler.postDelayed(() -> {
                    if (Enroll.state.phase == Enroll.Phase.DONE) Enroll.state = new Enroll.State(Enroll.Phase.STARTING, null, 0, null, null);
                }, 8000);
            }
            return;
        }
        vCode.setTextColor(Color.BLACK);
        vCode.setText(s.code == null ? "··· ···" : s.code.substring(0, 3) + " " + s.code.substring(3));
        long left = Math.max(0, (s.expiresAt - System.currentTimeMillis()) / 1000);
        String remain = left / 60 + ":" + String.format(Locale.ROOT, "%02d", left % 60);
        switch (s.phase) {
            case STARTING:
                set(vCodeStatus, getString(R.string.agent_enroll_starting), MUTED);
                break;
            case WAITING:
                set(vCodeStatus, getString(R.string.agent_enroll_waiting, remain), MUTED);
                break;
            case APPROVED:
                set(vCodeStatus, getString(R.string.agent_enroll_approved, s.storeName == null ? "" : s.storeName), OK);
                break;
            default:
                set(vCodeStatus, s.message != null ? s.message : getString(R.string.agent_enroll_offline), BAD);
        }
    }

    private LinearLayout box(LinearLayout parent, int strokeColor) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(dp(16), dp(14), dp(16), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(2), strokeColor);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        parent.addView(b, lp);
        b.setVisibility(View.GONE);
        return b;
    }

    private TextView text(LinearLayout parent, String value, int sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(color);
        parent.addView(t);
        return t;
    }

    private Button button(LinearLayout parent, String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        if (primary) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(BRAND);
            bg.setCornerRadius(dp(8));
            b.setBackground(bg);
            b.setTextColor(Color.WHITE);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        parent.addView(b, lp);
        return b;
    }

    private TextView row(LinearLayout parent, int labelRes) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(6), 0, dp(6));
        r.setGravity(Gravity.CENTER_VERTICAL);

        TextView k = new TextView(this);
        k.setText(labelRes);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        r.addView(k, new LinearLayout.LayoutParams(dp(160), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView v = new TextView(this);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        r.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        parent.addView(r);
        return v;
    }

    private static void set(TextView v, String text, int color) {
        v.setText(text);
        v.setTextColor(color);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
