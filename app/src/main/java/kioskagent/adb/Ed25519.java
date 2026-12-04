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

/**
 * edwards25519 점 계산(RFC 8032의 곡선 · 확장 좌표). 무선 디버깅 페어링(SPAKE2) 몇 번에만 쓰여 빠를 필요가 없어
 * BigInteger로 곧게 썼다 — 비밀값이 이 기기 안에서만 잠깐 쓰이고 바깥에서 시간을 잴 수 없어 상수 시간도 아니다.
 */
public final class Ed25519 {

    static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    /** 소수 위수 부분군의 위수 l = 2^252 + 27742317777372353535851937790883648493. */
    public static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.shiftLeft(1).mod(P);
    /** sqrt(-1) mod p. */
    private static final BigInteger SQRT_M1 = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);

    /** 확장 좌표 (X:Y:Z:T) — x = X/Z, y = Y/Z, xy = T/Z. */
    public static final class Point {
        final BigInteger x, y, z, t;

        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }

        static Point affine(BigInteger x, BigInteger y) {
            return new Point(x.mod(P), y.mod(P), BigInteger.ONE, x.multiply(y).mod(P));
        }

        public Point add(Point o) {
            BigInteger a = y.subtract(x).multiply(o.y.subtract(o.x)).mod(P);
            BigInteger b = y.add(x).multiply(o.y.add(o.x)).mod(P);
            BigInteger c = t.multiply(D2).multiply(o.t).mod(P);
            BigInteger d = z.shiftLeft(1).multiply(o.z).mod(P);
            BigInteger e = b.subtract(a);
            BigInteger f = d.subtract(c);
            BigInteger g = d.add(c);
            BigInteger h = b.add(a);
            return new Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P));
        }

        public Point negate() {
            return new Point(P.subtract(x).mod(P), y, z, P.subtract(t).mod(P));
        }

        public Point subtract(Point o) {
            return add(o.negate());
        }

        /** k·이 점 — k는 음 아닌 아무 크기(BoringSSL처럼 l로 줄이지 않은 값도 그대로 곱한다). */
        public Point multiply(BigInteger k) {
            if (k.signum() < 0) throw new IllegalArgumentException("negative scalar");
            Point r = IDENTITY;
            for (int i = k.bitLength() - 1; i >= 0; i--) {
                r = r.add(r);
                if (k.testBit(i)) r = r.add(this);
            }
            return r;
        }

        /** 32바이트 압축 — y 작은 끝 + 맨 위 비트에 x의 홀짝. */
        public byte[] encode() {
            BigInteger zi = z.modInverse(P);
            BigInteger ax = x.multiply(zi).mod(P);
            BigInteger ay = y.multiply(zi).mod(P);
            byte[] out = Bytes.toLittleEndian(ay, 32);
            if (ax.testBit(0)) out[31] |= (byte) 0x80;
            return out;
        }
    }

    public static final Point IDENTITY = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);

    /** 기준점 B(y = 4/5, x 짝수). */
    public static final Point BASE = Point.affine(
            new BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202"),
            new BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960"));

    private Ed25519() {}

    /** 압축 32바이트 → 점. 곡선 위가 아니면 null. */
    public static Point decode(byte[] in) {
        if (in == null || in.length != 32) return null;
        byte[] buf = in.clone();
        boolean sign = (buf[31] & 0x80) != 0;
        buf[31] &= 0x7f;
        BigInteger y = Bytes.fromLittleEndian(buf);
        if (y.compareTo(P) >= 0) return null;
        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        // x = u·v^3 · (u·v^7)^((p-5)/8)
        BigInteger v3 = v.modPow(BigInteger.valueOf(3), P);
        BigInteger v7 = v.modPow(BigInteger.valueOf(7), P);
        BigInteger x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P)).mod(P);
        BigInteger vx2 = v.multiply(x).multiply(x).mod(P);
        if (!vx2.equals(u)) {
            if (vx2.equals(P.subtract(u).mod(P))) {
                x = x.multiply(SQRT_M1).mod(P);
            } else {
                return null;
            }
        }
        if (x.signum() == 0 && sign) return null;
        if (x.testBit(0) != sign) x = P.subtract(x);
        return Point.affine(x, y);
    }

    /** 64바이트 작은 끝 값 mod l(BoringSSL x25519_sc_reduce와 같은 값). */
    public static BigInteger reduce64(byte[] in) {
        return Bytes.fromLittleEndian(in).mod(L);
    }
}
