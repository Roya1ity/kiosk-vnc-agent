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

import android.net.ssl.SSLSockets;

import android.os.Build;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;

/**
 * 무선 디버깅 「페어링 코드로 기기 페어링」 — 안드로이드 11 이상(이 기기 자신의 adbd와).
 * <ol>
 *   <li>TLS 1.3을 맺고 TLS에서 64바이트를 뽑는다(라벨 「adb-label\0」) — 비밀번호 = 숫자 6자리 + 그 64바이트(중간에서 가로채지 못하게).</li>
 *   <li>SPAKE2 값을 주고받는다(머리 6바이트: 판 1 · 종류 0 · 길이 큰 끝 4바이트).</li>
 *   <li>얻은 키로 HKDF-SHA256(「adb pairing_auth aes-128-gcm key」) → AES-128-GCM(nonce = 순번 8바이트 작은 끝 + 0 4바이트).</li>
 *   <li>우리 정보(8192바이트: 종류 0 = RSA 공개키 · adb 공개키 글자)를 암호로 보내고(종류 1) 상대 정보를 받아 풀린다 → 성공.
 *       숫자가 틀리면 adbd가 우리 것을 못 풀고 끊는다.</li>
 * </ol>
 */
public final class AdbPairing {

    /** 숫자가 틀렸거나(상대가 못 풂) 상대 것을 우리가 못 풂. */
    public static final class WrongCodeException extends IOException {
        WrongCodeException(String m) {
            super(m);
        }
    }

    private static final byte HEADER_VERSION = 1;
    private static final byte TYPE_SPAKE2 = 0;
    private static final byte TYPE_PEER_INFO = 1;
    private static final int PEER_INFO_SIZE = 8192;
    private static final int MAX_PAYLOAD = PEER_INFO_SIZE * 2;
    private static final byte[] HKDF_INFO = "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII);

    private AdbPairing() {}

    private static final String EXPORT_LABEL = "adb-label\0";
    private static final int EXPORT_LENGTH = 64;

    /**
     * @param forceBouncyCastle 시험용 — 안드로이드 12 이상에서도 BouncyCastle 길로(디버그판 `debug.agent.pair_bc`).
     */
    public static void pair(String host, int port, String code, AdbKey key, String keyName, boolean forceBouncyCastle)
            throws IOException {
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 5000);
        raw.setSoTimeout(15000);
        // 안드로이드 12(API 31)부터는 플랫폼 TLS의 공개 API로 키 값을 뽑고, 11은 BouncyCastle TLS로 맺는다(BcTls 설명).
        boolean platform = Build.VERSION.SDK_INT >= 31 && !forceBouncyCastle;
        Closeable session;
        byte[] ekm;
        InputStream in;
        OutputStream out;
        try {
            if (platform) {
                SSLSocket tls = AdbTls.wrap(raw, host, port, key);
                session = tls;
                if (!SSLSockets.isSupportedSocket(tls)) throw new IOException("TLS export not supported");
                ekm = SSLSockets.exportKeyingMaterial(tls, EXPORT_LABEL, null, EXPORT_LENGTH);
                in = tls.getInputStream();
                out = tls.getOutputStream();
            } else {
                BcTls tls = BcTls.open(raw, key, EXPORT_LABEL, EXPORT_LENGTH);
                session = tls;
                ekm = tls.keyingMaterial;
                in = tls.in;
                out = tls.out;
            }
        } catch (IOException | RuntimeException e) {
            raw.close();
            throw e;
        }
        // 닫는 순서: TLS 먼저 · 원 소켓 나중(try-with-resources는 거꾸로 닫는다 — 원 소켓이 먼저 닫히면 BouncyCastle이
        // close_notify를 쓰다 「Socket closed」를 던져 성공한 페어링이 실패로 보인다 · 12-03 에뮬레이터 13).
        try (Socket ignoredRaw = raw; Closeable ignored = session) {
            if (ekm == null || ekm.length != EXPORT_LENGTH) throw new IOException("no keying material");
            byte[] password = Bytes.concat(code.getBytes(StandardCharsets.US_ASCII), ekm);

            Spake2 spake = Spake2.client();
            write(out, TYPE_SPAKE2, spake.generateMessage(password));
            byte[] theirMsg = read(in, TYPE_SPAKE2);
            byte[] keyMaterial;
            try {
                keyMaterial = spake.processMessage(theirMsg);
            } catch (IllegalArgumentException e) {
                throw new IOException("bad SPAKE2 message: " + e.getMessage());
            }
            byte[] aesKey = hkdfSha256(keyMaterial, HKDF_INFO, 16);

            byte[] info = new byte[PEER_INFO_SIZE];
            info[0] = 0; // ADB_RSA_PUB_KEY
            byte[] pub = key.adbPublicKey(keyName).getBytes(StandardCharsets.US_ASCII);
            if (pub.length > PEER_INFO_SIZE - 2) throw new IOException("public key too long");
            System.arraycopy(pub, 0, info, 1, pub.length);
            write(out, TYPE_PEER_INFO, gcm(Cipher.ENCRYPT_MODE, aesKey, 0, info));

            byte[] theirs;
            try {
                theirs = read(in, TYPE_PEER_INFO);
            } catch (EOFException e) {
                // 숫자가 틀리면 adbd가 우리 정보를 못 풀고 바로 끊는다.
                throw new WrongCodeException("peer closed after peer info");
            }
            byte[] plain = gcm(Cipher.DECRYPT_MODE, aesKey, 0, theirs); // 못 풀면 WrongCodeException
            if (plain.length != PEER_INFO_SIZE) throw new IOException("bad peer info size " + plain.length);
        }
    }

    private static void write(OutputStream out, byte type, byte[] payload) throws IOException {
        byte[] h = new byte[6];
        h[0] = HEADER_VERSION;
        h[1] = type;
        int n = payload.length;
        h[2] = (byte) (n >>> 24);
        h[3] = (byte) (n >>> 16);
        h[4] = (byte) (n >>> 8);
        h[5] = (byte) n;
        out.write(Bytes.concat(h, payload));
        out.flush();
    }

    private static byte[] read(InputStream in, byte expectType) throws IOException {
        byte[] h = Bytes.readFully(in, 6);
        if (h[0] != HEADER_VERSION) throw new IOException("bad pairing header version " + h[0]);
        if (h[1] != expectType) throw new IOException("unexpected pairing packet type " + h[1]);
        int n = (h[2] & 0xff) << 24 | (h[3] & 0xff) << 16 | (h[4] & 0xff) << 8 | (h[5] & 0xff);
        if (n <= 0 || n > MAX_PAYLOAD) throw new IOException("bad pairing payload size " + n);
        return Bytes.readFully(in, n);
    }

    private static byte[] gcm(int mode, byte[] key, long sequence, byte[] data) throws IOException {
        try {
            byte[] nonce = new byte[12];
            for (int i = 0; i < 8; i++) nonce[i] = (byte) (sequence >>> (8 * i));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            return c.doFinal(data);
        } catch (AEADBadTagException e) {
            throw new WrongCodeException("cannot decrypt peer info");
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /** HKDF-SHA256(소금 없음 = 0 32바이트와 같음). */
    static byte[] hkdfSha256(byte[] ikm, byte[] info, int length) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            byte[] out = new byte[length];
            byte[] t = new byte[0];
            int off = 0;
            for (int i = 1; off < length; i++) {
                mac.update(t);
                mac.update(info);
                mac.update((byte) i);
                t = mac.doFinal();
                int n = Math.min(t.length, length - off);
                System.arraycopy(t, 0, out, off, n);
                off += n;
            }
            return out;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }
}
