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

import android.os.Bundle;
import android.util.TypedValue;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import net.christianbeier.droidvnc_ng.BuildConfig;
import net.christianbeier.droidvnc_ng.R;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/** 오픈소스 고지 — GPL 의무(고친 판임을 알리고, 소스 주소와 라이선스 전문을 보여 준다). */
public class LicenseActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        TextView tv = new TextView(this);
        tv.setPadding(pad, pad, pad, pad);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextIsSelectable(true);
        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.agent_license_intro, BuildConfig.UPSTREAM_VERSION, BuildConfig.SOURCE_URL));
        sb.append("\n\n");
        // bouncycastle — [자동 설정] 페어링 TLS(안드로이드 11 · bctls · MIT · 2026-12-03).
        for (String f : new String[]{"COPYING", "libjpeg-turbo-LICENSE.md", "bouncycastle-LICENSE.md"}) {
            sb.append("──────── ").append(f).append(" ────────\n\n");
            sb.append(readAsset("licenses/" + f)).append("\n\n");
        }
        tv.setText(sb.toString());
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
    }

    private String readAsset(String path) {
        try (InputStream in = getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "(" + path + ")";
        }
    }
}
