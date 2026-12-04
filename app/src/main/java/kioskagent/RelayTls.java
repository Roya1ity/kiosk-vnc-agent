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

import android.util.Base64;

import net.christianbeier.droidvnc_ng.BuildConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 중계기로 나가는 TLS 연결. 중계기 인증서의 공개키 지문(SHA-256 SPKI)이 앱에 박힌 목록과
 * 같을 때만 붙는다(인증서 고정). 가게 와이파이에서 누가 가로채도 연결이 맺어지지 않는다.
 */
public final class RelayTls {

    private RelayTls() {}

    public static Set<String> pins() {
        Set<String> out = new HashSet<>();
        for (String p : BuildConfig.RELAY_PINS.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** TLS에 실을 이름(SNI). 비어 있으면 접속 주소 — 운영은 Caddy가 이 이름을 보고 중계기 전용 키를 내민다. */
    static String sniHost() {
        String sni = BuildConfig.RELAY_SNI.trim();
        return sni.isEmpty() ? BuildConfig.RELAY_HOST : sni;
    }

    /**
     * 중계기에 붙어 TLS 손잡기(+ WS 경로가 있으면 WebSocket 손잡기)까지 마친 연결. 실패하면 IOException.
     * 인증서는 공개키 지문만 본다(날짜 · 발급자는 안 본다 — 시계가 틀린 키오스크도 붙게).
     */
    public static RelayLink connect(int connectTimeoutMs, int readTimeoutMs) throws IOException {
        final Set<String> pins = pins();
        if (pins.isEmpty()) throw new IOException("no relay pin configured");

        X509TrustManager tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("client certs not used");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("empty chain");
                String pin = spkiPin(chain[0]);
                if (!pins.contains(pin)) throw new CertificateException("relay key not pinned: " + pin);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        Socket raw = new Socket();
        try {
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            raw.connect(new InetSocketAddress(BuildConfig.RELAY_HOST, BuildConfig.RELAY_PORT), connectTimeoutMs);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{tm}, null);
            String sni = sniHost();
            SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, sni, BuildConfig.RELAY_PORT, true);
            if (!isIpLiteral(sni)) {
                SSLParameters p = s.getSSLParameters();
                p.setServerNames(Collections.singletonList(new SNIHostName(sni)));
                s.setSSLParameters(p);
            }
            s.setSoTimeout(readTimeoutMs);
            s.startHandshake();
            String path = BuildConfig.RELAY_WS_PATH.trim();
            return path.isEmpty() ? RelayLink.raw(s) : RelayLink.websocket(s, sni, path);
        } catch (IOException e) {
            try { raw.close(); } catch (IOException ignored) {}
            throw e;
        } catch (Exception e) {
            try { raw.close(); } catch (IOException ignored) {}
            throw new IOException(e);
        }
    }

    private static boolean isIpLiteral(String h) {
        return h.matches("[0-9.]+") || h.contains(":");
    }

    static String spkiPin(X509Certificate cert) throws CertificateException {
        try {
            byte[] spki = cert.getPublicKey().getEncoded();
            byte[] h = MessageDigest.getInstance("SHA-256").digest(spki);
            return Base64.encodeToString(h, Base64.NO_WRAP);
        } catch (Exception e) {
            throw new CertificateException(e);
        }
    }

    /** JSON 한 줄 보내기('\n'으로 끝). */
    public static void writeLine(OutputStream out, String json) throws IOException {
        synchronized (out) {
            out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /**
     * 한 줄 읽기. 버퍼 없이 한 바이트씩 읽는다 — 데이터 연결에서는 첫 줄 뒤가 바로 화면 바이트라
     * 미리 읽어 버리면 안 된다. 연결이 끝나면 null.
     */
    public static String readLine(InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) return buf.size() == 0 ? null : buf.toString("UTF-8");
            if (b == '\n') return buf.toString("UTF-8");
            if (buf.size() >= maxBytes) throw new IOException("line too long");
            buf.write(b);
        }
    }
}
