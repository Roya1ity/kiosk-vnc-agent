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

import android.text.TextUtils;

import net.christianbeier.droidvnc_ng.BuildConfig;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * CRM과 말하는 곳(2026-12-03 · 원격 등록). 로그인 없는 세 길만 부른다:
 * <ul>
 *   <li>{@code POST /api/remote-enroll/pair {platform:"android", hostName}} → 숫자 6자리 · 비밀 표(token) · 끝나는 때</li>
 *   <li>{@code GET /api/remote-enroll/pair} + 표 → waiting · approved · done · expired</li>
 *   <li>{@code POST /api/remote-enroll/pair/android} + 표 → 기기번호 · 기기 비밀(provision) · 가게 이름</li>
 * </ul>
 * 운영판은 시스템 인증서로 확인하고, 로컬판(CRM_PINNED)은 중계기와 같은 개발 열쇠라 중계기 지문으로 확인한다.
 * 숫자는 화면에 보이니 남이 알 수 있다 — 그래서 승인 결과는 숫자가 아니라 이 앱만 가진 표로만 받는다.
 */
final class CrmApi {

    /** CRM이 준 오류(글이 있으면 화면에 그대로) 또는 연결 실패. */
    static final class ApiException extends IOException {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_BODY = 64 * 1024;

    private static volatile SSLSocketFactory pinnedFactory;

    private CrmApi() {}

    static JSONObject startPairing(String hostName) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("platform", "android");
            body.put("hostName", hostName);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        return call("POST", "/api/remote-enroll/pair", null, body);
    }

    static JSONObject pairingState(String token) throws IOException {
        return call("GET", "/api/remote-enroll/pair", token, null);
    }

    static JSONObject redeem(String token, String hostName) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("hostName", hostName);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        return call("POST", "/api/remote-enroll/pair/android", token, body);
    }

    /**
     * [자동 설정] 동안 몇 초마다 — 지금 단계를 알리고, 직원이 CRM에 넣은 무선 디버깅 페어링 숫자를 받아 간다(없으면 null).
     * 원격 프로그램으로 들어간 직원은 키오스크 알림 칸을 내리지 않고 숫자를 CRM에 넣는다(안드로이드 12 이상은 알림 칸을 내리면
     * 페어링 창이 닫힌다 · 2026-12-03). 기기 비밀로 묻는다 — CRM `POST /api/remote-devices/android/setup`.
     */
    static String setupPoll(String provision, String state, String message) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("state", state);
            if (message != null) body.put("message", message.length() > 200 ? message.substring(0, 200) : message);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        JSONObject res = call("POST", "/api/remote-devices/android/setup", provision, body);
        String code = res.optString("code", "");
        return code.length() == 6 && TextUtils.isDigitsOnly(code) ? code : null;
    }

    private static JSONObject call(String method, String path, String token, JSONObject body) throws IOException {
        URL url = new URL(BuildConfig.CRM_BASE.replaceAll("/+$", "") + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            if (conn instanceof HttpsURLConnection && BuildConfig.CRM_PINNED) {
                HttpsURLConnection https = (HttpsURLConnection) conn;
                https.setSSLSocketFactory(pinnedFactory());
                // 이름 대신 공개키 지문으로 확인한다(개발 열쇠엔 이 PC 주소가 안 적혀 있다).
                https.setHostnameVerifier((host, session) -> true);
            }
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "kiosk-vnc-agent/" + BuildConfig.VERSION_NAME);
            if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = in == null ? "" : readAll(in);
            JSONObject json;
            try {
                json = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (JSONException e) {
                throw new ApiException(status, "서버 답을 읽지 못했습니다(" + status + ")");
            }
            if (status >= 400) {
                String msg = json.optString("error", "");
                throw new ApiException(status, msg.isEmpty() ? "서버 오류(" + status + ")" : msg);
            }
            return json;
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream src = in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = src.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_BODY) throw new IOException("response too large");
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** 로컬판 — 중계기 지문(RELAY_PINS)이 맞는 열쇠에만 붙는 TLS. */
    private static SSLSocketFactory pinnedFactory() throws IOException {
        SSLSocketFactory f = pinnedFactory;
        if (f != null) return f;
        final Set<String> pins = RelayTls.pins();
        if (pins.isEmpty()) throw new IOException("no pin configured");
        X509TrustManager tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("client certs not used");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("empty chain");
                String pin = RelayTls.spkiPin(chain[0]);
                if (!pins.contains(pin)) throw new CertificateException("crm key not pinned: " + pin);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{tm}, null);
            f = ctx.getSocketFactory();
        } catch (Exception e) {
            throw new IOException(e);
        }
        pinnedFactory = f;
        return f;
    }
}
