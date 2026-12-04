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

package kioskagent.adb;

import java.io.IOException;
import java.net.Socket;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * adbd와 맺는 TLS 1.3(페어링 · 연결 둘 다). 우리 열쇠를 클라이언트 인증서로 내밀고(adbd가 꼭 요구한다), adbd 인증서는 묻지 않고 받는다 —
 * 상대는 이 기기 자신(127.0.0.1)이고, 페어링은 숫자(SPAKE2)로 · 연결은 adbd가 우리 열쇠로 서로 확인한다.
 */
final class AdbTls {

    private static final X509TrustManager ANY = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    private AdbTls() {}

    static SSLSocket wrap(Socket raw, String host, int port, AdbKey key) throws IOException {
        try {
            SSLContext ctx;
            try {
                ctx = SSLContext.getInstance("TLSv1.3");
            } catch (Exception e) {
                ctx = SSLContext.getInstance("TLS");
            }
            ctx.init(new KeyManager[]{key.keyManager()}, new TrustManager[]{ANY}, new SecureRandom());
            SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
            s.setUseClientMode(true);
            s.setEnabledProtocols(new String[]{"TLSv1.3"});
            s.startHandshake();
            return s;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }
}
