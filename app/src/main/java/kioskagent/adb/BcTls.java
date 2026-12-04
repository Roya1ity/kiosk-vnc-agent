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

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.CertificateEntry;
import org.bouncycastle.tls.CertificateRequest;
import org.bouncycastle.tls.DefaultTlsClient;
import org.bouncycastle.tls.ProtocolVersion;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.TlsAuthentication;
import org.bouncycastle.tls.TlsClientProtocol;
import org.bouncycastle.tls.TlsCredentials;
import org.bouncycastle.tls.TlsServerCertificate;
import org.bouncycastle.tls.crypto.TlsCertificate;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * 페어링용 TLS 1.3 — BouncyCastle 저수준 TLS(순수 자바 · Bouncy Castle Licence = MIT식이라 GPL-2.0과 함께 쓴다).
 * <p>
 * 왜: 페어링은 TLS에서 키 값 64바이트를 뽑아야 하는데(RFC 8446 exporter), 안드로이드 공개 API
 * {@code android.net.ssl.SSLSockets.exportKeyingMaterial}은 안드로이드 12(API 31)부터만 있다. 안드로이드 11에선 플랫폼
 * Conscrypt의 같은 함수가 숨은 API(blocked)라 부를 수 없다(12-03 에뮬레이터 11에서 NoSuchMethodError). 그래서 11은 이 길로 맺는다.
 * adbd 조건: TLS 1.3만 · 클라이언트 인증서 필수(우리 열쇠 · 서명은 rsa_pss_rsae_sha256) · adbd 인증서는 묻지 않고 받는다
 * (상대는 이 기기 자신이고, 맞는 상대인지는 숫자로 맺는 SPAKE2가 가린다 — 키 값이 TLS 세션에 묶여 있어 가로채지 못한다).
 */
final class BcTls implements Closeable {

    final byte[] keyingMaterial;
    final InputStream in;
    final OutputStream out;
    private final TlsClientProtocol protocol;

    private BcTls(TlsClientProtocol protocol, byte[] keyingMaterial) {
        this.protocol = protocol;
        this.keyingMaterial = keyingMaterial;
        this.in = protocol.getInputStream();
        this.out = protocol.getOutputStream();
    }

    @Override
    public void close() {
        try {
            protocol.close();
        } catch (IOException ignored) {
            // 상대가 먼저 끊었으면 close_notify를 못 써도 그만이다.
        }
    }

    /** raw 위에 TLS 1.3을 맺고 키 값을 뽑는다(라벨은 끝 NUL까지 글자 그대로 · context 없음). */
    static BcTls open(Socket raw, AdbKey key, String exportLabel, int exportLength) throws IOException {
        BcTlsCrypto crypto = new BcTlsCrypto(new SecureRandom());
        AsymmetricKeyParameter privateKey = PrivateKeyFactory.createKey(key.privateKey.getEncoded());
        byte[] certificateDer;
        try {
            certificateDer = key.certificate.getEncoded();
        } catch (Exception e) {
            throw new IOException(e);
        }
        Client client = new Client(crypto, privateKey, certificateDer, exportLabel, exportLength);
        TlsClientProtocol protocol = new TlsClientProtocol(raw.getInputStream(), raw.getOutputStream());
        protocol.connect(client);
        if (client.keyingMaterial == null) {
            protocol.close();
            throw new IOException("no keying material");
        }
        return new BcTls(protocol, client.keyingMaterial);
    }

    private static final class Client extends DefaultTlsClient {
        private final AsymmetricKeyParameter privateKey;
        private final byte[] certificateDer;
        private final String exportLabel;
        private final int exportLength;
        byte[] keyingMaterial;

        Client(BcTlsCrypto crypto, AsymmetricKeyParameter privateKey, byte[] certificateDer, String exportLabel,
               int exportLength) {
            super(crypto);
            this.privateKey = privateKey;
            this.certificateDer = certificateDer;
            this.exportLabel = exportLabel;
            this.exportLength = exportLength;
        }

        @Override
        protected ProtocolVersion[] getSupportedVersions() {
            return ProtocolVersion.TLSv13.only();
        }

        /** BouncyCastle은 키 값을 손잡기가 끝나는 이 순간에만 뽑게 한다(그 뒤엔 IllegalStateException · 12-03 에뮬레이터 13). */
        @Override
        public void notifyHandshakeComplete() throws IOException {
            super.notifyHandshakeComplete();
            keyingMaterial = context.exportKeyingMaterial(exportLabel, null, exportLength);
        }

        @Override
        public TlsAuthentication getAuthentication() {
            return new TlsAuthentication() {
                @Override
                public void notifyServerCertificate(TlsServerCertificate serverCertificate) {
                    // 이 기기 자신의 adbd — 인증서는 묻지 않는다(위 설명).
                }

                @Override
                public TlsCredentials getClientCredentials(CertificateRequest request) throws IOException {
                    BcTlsCrypto crypto = (BcTlsCrypto) getCrypto();
                    TlsCertificate certificate = crypto.createCertificate(certificateDer);
                    Certificate chain = new Certificate(request.getCertificateRequestContext(),
                            new CertificateEntry[]{new CertificateEntry(certificate, null)});
                    return new BcDefaultTlsCredentialedSigner(new TlsCryptoParameters(context), crypto, privateKey, chain,
                            SignatureAndHashAlgorithm.rsa_pss_rsae_sha256);
                }
            };
        }
    }
}
