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

import android.content.Context;
import android.util.Base64;

import net.christianbeier.droidvnc_ng.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

/**
 * 이 앱의 adb 열쇠(RSA 2048) — 무선 디버깅에 페어링할 때 공개키를 넘기고(adbd가 「페어링된 기기」로 기억), 연결할 때 TLS 클라이언트
 * 인증서로 같은 열쇠를 내민다. 열쇠는 앱 안 저장소(files/adbkey)에만 있고 밖으로 안 나간다. 인증서는 열쇠로 스스로 서명한 X.509 v3.
 */
public final class AdbKey {

    private static final String FILE = "adbkey";
    private static final String ALIAS = "adb";

    public final PrivateKey privateKey;
    public final RSAPublicKey publicKey;
    public final X509Certificate certificate;

    private AdbKey(PrivateKey priv, RSAPublicKey pub, X509Certificate cert) {
        this.privateKey = priv;
        this.publicKey = pub;
        this.certificate = cert;
    }

    /** 있으면 읽고 없으면 만든다. */
    public static synchronized AdbKey load(Context c) throws IOException {
        File f = new File(c.getFilesDir(), FILE);
        try {
            KeyFactory kf = KeyFactory.getInstance("RSA");
            PrivateKey priv = null;
            if (f.exists()) {
                try {
                    priv = kf.generatePrivate(new PKCS8EncodedKeySpec(readFile(f)));
                } catch (Exception ignored) {
                    priv = null; // 깨졌으면 새로
                }
            }
            if (priv == null) {
                KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
                // 공개 지수를 65537로 못 박는다 — 다시 읽을 땐 지수를 개인키에서 못 꺼낼 수 있어 이 값으로 공개키를 만든다(아래).
                g.initialize(new java.security.spec.RSAKeyGenParameterSpec(2048, java.security.spec.RSAKeyGenParameterSpec.F4), new SecureRandom());
                KeyPair kp = g.generateKeyPair();
                priv = kp.getPrivate();
                File tmp = new File(c.getFilesDir(), FILE + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(priv.getEncoded());
                }
                if (!tmp.renameTo(f)) throw new IOException("cannot save adb key");
            }
            // 파일에서 다시 읽은 키는 안드로이드(Conscrypt)가 CRT 없는 형(OpenSSLRSAPrivateKey)으로 줄 수 있다 —
            // 그땐 RSAPrivateCrtKey로 바꾸면 깨진다(12-03 에뮬레이터 페어링 시험에서 ClassCastException). 법(n)은 늘 있고 지수는 65537.
            BigInteger modulus = ((java.security.interfaces.RSAPrivateKey) priv).getModulus();
            BigInteger exponent = priv instanceof java.security.interfaces.RSAPrivateCrtKey
                    ? ((java.security.interfaces.RSAPrivateCrtKey) priv).getPublicExponent()
                    : java.security.spec.RSAKeyGenParameterSpec.F4;
            RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(new RSAPublicKeySpec(modulus, exponent));
            X509Certificate cert = selfSign(priv, pub);
            return new AdbKey(priv, pub, cert);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /**
     * adb 공개키 글자 — 안드로이드 RSAPublicKey 구조(낱말 수 · n0inv · n · R² mod n · e, 모두 작은 끝)를 base64로 + 「 이름」.
     * adbd가 이 글자를 adb_keys에 적고, 연결 때 TLS 인증서의 열쇠를 같은 모양으로 바꿔 맞춰 본다.
     */
    public String adbPublicKey(String name) {
        BigInteger n = publicKey.getModulus();
        int words = 64; // 2048비트
        byte[] out = new byte[4 + 4 + 256 + 256 + 4];
        Bytes.putIntLE(out, 0, words);
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32);
        Bytes.putIntLE(out, 4, n0inv.intValue());
        System.arraycopy(Bytes.toLittleEndian(n, 256), 0, out, 8, 256);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        System.arraycopy(Bytes.toLittleEndian(rr, 256), 0, out, 8 + 256, 256);
        Bytes.putIntLE(out, 8 + 512, publicKey.getPublicExponent().intValue());
        return Base64.encodeToString(out, Base64.NO_WRAP) + " " + name;
    }

    /** TLS에 내밀 열쇠 · 인증서(서버가 무엇을 요구하든 이것 하나). */
    public X509ExtendedKeyManager keyManager() {
        return new X509ExtendedKeyManager() {
            @Override
            public String[] getClientAliases(String keyType, Principal[] issuers) {
                return new String[]{ALIAS};
            }

            @Override
            public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return ALIAS;
            }

            @Override
            public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
                return ALIAS;
            }

            @Override
            public String[] getServerAliases(String keyType, Principal[] issuers) {
                return null;
            }

            @Override
            public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return null;
            }

            @Override
            public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[]{certificate};
            }

            @Override
            public PrivateKey getPrivateKey(String alias) {
                return privateKey;
            }
        };
    }

    private static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
    }

    // ── 스스로 서명한 X.509 v3 인증서(DER) ──

    private static X509Certificate selfSign(PrivateKey priv, RSAPublicKey pub) throws Exception {
        byte[] sha256WithRsa = seq(oid(new int[]{1, 2, 840, 113549, 1, 1, 11}), new byte[]{0x05, 0x00});
        byte[] name = seq(set(seq(oid(new int[]{2, 5, 4, 3}), tlv(0x0c, BuildConfig.ADB_KEY_NAME.getBytes(StandardCharsets.UTF_8)))));
        byte[] validity = seq(tlv(0x17, "200101000000Z".getBytes(StandardCharsets.US_ASCII)),
                tlv(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII)));
        byte[] tbs = seq(
                tlv(0xa0, tlv(0x02, new byte[]{0x02})),         // [0] 판 = v3
                tlv(0x02, new byte[]{0x01}),                     // 일련번호
                sha256WithRsa,
                name,
                validity,
                name,
                pub.getEncoded());                               // SubjectPublicKeyInfo
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(priv);
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bitString = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bitString, 1, sig.length); // 앞 1바이트 = 남는 비트 0
        byte[] der = seq(tbs, sha256WithRsa, tlv(0x03, bitString));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(der));
    }

    private static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = value.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0x82);
            out.write(len >> 8);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write(len >> 16);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    private static byte[] seq(byte[]... parts) {
        return tlv(0x30, Bytes.concat(parts));
    }

    private static byte[] set(byte[]... parts) {
        return tlv(0x31, Bytes.concat(parts));
    }

    private static byte[] oid(int[] arcs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            byte[] tmp = new byte[5];
            int n = 0;
            do {
                tmp[n++] = (byte) (v & 0x7f);
                v >>>= 7;
            } while (v != 0);
            for (int j = n - 1; j >= 0; j--) out.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, out.toByteArray());
    }
}
