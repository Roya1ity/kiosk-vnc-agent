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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * SPAKE2(edwards25519) — 안드로이드 무선 디버깅 페어링(adbd)이 쓰는 모양 그대로. 숫자 6자리(+ TLS에서 뽑은 64바이트)를 아는
 * 두 쪽만 같은 키를 얻는다. 이 앱은 늘 페어링을 거는 쪽(앨리스 · 이름 「adb pair client\0」)이다.
 *
 * 규칙(adbd가 쓰는 BoringSSL SPAKE2와 맞춤):
 * <ul>
 *   <li>내 비밀 x = (64바이트 난수 mod l)·8. 보내는 값 X* = x·B + w·M (앨리스는 M · 상대는 N).</li>
 *   <li>w = SHA-512(비밀번호) mod l에 l · 2l · 4l을 골라 더해 8의 배수로 만든 값(작은 위수 성분을 지움).</li>
 *   <li>키 = SHA-512(길이 붙인 앨리스 이름 · 밥 이름 · 앨리스 값 · 밥 값 · x·(Y* − w·N) · SHA-512(비밀번호)) — 길이는 8바이트 작은 끝.</li>
 * </ul>
 * M · N은 「edwards25519 point generation seed (M) / (N)」을 SHA-256으로 되풀이해 처음 풀리는 점(공개된 값 · 아래 hex).
 */
public final class Spake2 {

    /** 「adb pair client」 + 끝 NUL. */
    public static final byte[] CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.US_ASCII);
    /** 「adb pair server」 + 끝 NUL. */
    public static final byte[] SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.US_ASCII);

    static final String M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e";
    static final String N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778";

    private static final Ed25519.Point M = Ed25519.decode(Bytes.hex(M_HEX));
    private static final Ed25519.Point N = Ed25519.decode(Bytes.hex(N_HEX));

    private final byte[] myName;
    private final byte[] theirName;
    private final boolean alice;
    private BigInteger privateKey;
    private BigInteger passwordScalar;
    private byte[] passwordHash;
    private byte[] myMsg;

    public Spake2(boolean alice, byte[] myName, byte[] theirName) {
        this.alice = alice;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    /** 페어링 거는 쪽(adb 클라이언트). */
    public static Spake2 client() {
        return new Spake2(true, CLIENT_NAME, SERVER_NAME);
    }

    /** 내 32바이트 값을 만든다. */
    public byte[] generateMessage(byte[] password) {
        return generateMessage(password, null);
    }

    /** 시험용 — 난수 64바이트를 넘겨 같은 값을 다시 만든다. */
    byte[] generateMessage(byte[] password, byte[] random64) {
        if (M == null || N == null) throw new IllegalStateException("bad SPAKE2 points");
        byte[] r = random64;
        if (r == null) {
            r = new byte[64];
            new SecureRandom().nextBytes(r);
        }
        privateKey = Ed25519.reduce64(r).shiftLeft(3);
        Ed25519.Point p = Ed25519.BASE.multiply(privateKey);

        passwordHash = sha512(password);
        BigInteger w = Ed25519.reduce64(passwordHash);
        // BoringSSL과 같은 값 — 아래 세 비트를 l · 2l · 4l로 지워 8의 배수로(작은 위수 성분이 사라진다).
        BigInteger order = Ed25519.L;
        if (w.testBit(0)) w = w.add(order);
        order = order.shiftLeft(1);
        if (w.testBit(1)) w = w.add(order);
        order = order.shiftLeft(1);
        if (w.testBit(2)) w = w.add(order);
        passwordScalar = w;

        Ed25519.Point mask = (alice ? M : N).multiply(passwordScalar);
        myMsg = p.add(mask).encode();
        return myMsg.clone();
    }

    /** 상대 32바이트 값 → 64바이트 키. 상대 값이 곡선 위가 아니면 예외. */
    public byte[] processMessage(byte[] theirMsg) {
        if (myMsg == null) throw new IllegalStateException("generateMessage first");
        if (theirMsg == null || theirMsg.length != 32) throw new IllegalArgumentException("bad message length");
        Ed25519.Point q = Ed25519.decode(theirMsg);
        if (q == null) throw new IllegalArgumentException("peer point not on curve");
        Ed25519.Point peersMask = (alice ? N : M).multiply(passwordScalar);
        Ed25519.Point shared = q.subtract(peersMask).multiply(privateKey);
        byte[] dh = shared.encode();
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-512");
            if (alice) {
                update(sha, myName);
                update(sha, theirName);
                update(sha, myMsg);
                update(sha, theirMsg);
            } else {
                update(sha, theirName);
                update(sha, myName);
                update(sha, theirMsg);
                update(sha, myMsg);
            }
            update(sha, dh);
            update(sha, passwordHash);
            return sha.digest();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void update(MessageDigest sha, byte[] data) {
        long len = data.length;
        byte[] le = new byte[8];
        for (int i = 0; i < 8; i++) {
            le[i] = (byte) (len & 0xff);
            len >>>= 8;
        }
        sha.update(le);
        sha.update(data);
    }

    static byte[] sha512(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 공개 시드로 M · N을 다시 찾는다(시험에서 hex와 맞춰 본다). */
    static Ed25519.Point generatePoint(String seed) {
        try {
            byte[] v = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.US_ASCII));
            for (int i = 0; i < 1000; i++) {
                Ed25519.Point p = Ed25519.decode(v);
                if (p != null) return p;
                v = MessageDigest.getInstance("SHA-256").digest(v);
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return null;
    }
}
