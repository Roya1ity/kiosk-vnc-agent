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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * 무선 디버깅 연결(이 기기 자신의 adbd) — adb 규약으로 셸 명령을 돌린다.
 * CNXN(평문) → adbd가 STLS로 TLS를 요구 → STLS → TLS 1.3(우리 열쇠 = 페어링 때 넘긴 열쇠) → adbd CNXN → OPEN 「shell:…」 → WRTE · OKAY → CLSE.
 * 머리 24바이트(명령 · 인자 둘 · 길이 · 합 · 명령 반전, 모두 작은 끝).
 */
public final class AdbShell implements Closeable {

    /** adbd가 우리 열쇠를 모른다(페어링부터). */
    public static final class NotPairedException extends IOException {
        NotPairedException(String m, Throwable cause) {
            super(m, cause);
        }
    }

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_AUTH = 0x48545541;
    private static final int A_STLS = 0x534c5453;
    private static final int A_VERSION = 0x01000001;
    private static final int A_STLS_VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 1024 * 1024;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private int nextLocalId = 1;

    private AdbShell(Socket socket) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    private static final class Packet {
        int command, arg0, arg1;
        byte[] data;
    }

    public static AdbShell connect(String host, int port, AdbKey key) throws IOException {
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 5000);
        raw.setSoTimeout(15000);
        try {
            InputStream rin = raw.getInputStream();
            OutputStream rout = raw.getOutputStream();
            send(rout, A_CNXN, A_VERSION, MAX_PAYLOAD, "host::\0".getBytes(StandardCharsets.US_ASCII));
            Packet p = receive(rin);
            if (p.command == A_AUTH) throw new NotPairedException("adbd asked AUTH (no TLS)", null);
            if (p.command != A_STLS) throw new IOException("unexpected first packet " + Integer.toHexString(p.command));
            send(rout, A_STLS, A_STLS_VERSION, 0, new byte[0]);
            SSLSocket tls;
            try {
                tls = AdbTls.wrap(raw, host, port, key);
            } catch (SSLException e) {
                throw new NotPairedException("TLS refused — key not paired", e);
            }
            AdbShell shell = new AdbShell(tls);
            Packet c;
            try {
                c = receive(shell.in);
            } catch (SSLException e) {
                // TLS 1.3은 클라이언트 인증서 거절이 손잡기 뒤 첫 읽기에서 드러난다.
                throw new NotPairedException("TLS refused after handshake — key not paired", e);
            }
            if (c.command != A_CNXN) throw new IOException("expected CNXN, got " + Integer.toHexString(c.command));
            return shell;
        } catch (IOException e) {
            try { raw.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    /**
     * 이 자리가 무선 디버깅(TLS) adbd인지 — CNXN을 보내 STLS가 오면 그렇다(아무것도 넘기지 않고 바로 끊는다).
     * {@link AdbPortScan}이 mDNS로 연결 자리를 못 찾을 때 쓴다.
     */
    static boolean answersStls(String host, int port, int connectTimeoutMs, int readTimeoutMs) {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            raw.setSoTimeout(readTimeoutMs);
            send(raw.getOutputStream(), A_CNXN, A_VERSION, MAX_PAYLOAD, "host::\0".getBytes(StandardCharsets.US_ASCII));
            return receive(raw.getInputStream()).command == A_STLS;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 셸 명령 하나를 돌려 나온 글자를 받는다(명령이 끝나 adbd가 CLSE를 보낼 때까지). */
    public String run(String command) throws IOException {
        int localId = nextLocalId++;
        send(out, A_OPEN, localId, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int remoteId = 0;
        while (true) {
            Packet p = receive(in);
            if (p.arg1 != localId) continue; // 다른 흐름
            switch (p.command) {
                case A_OKAY:
                    remoteId = p.arg0;
                    break;
                case A_WRTE:
                    buf.write(p.data, 0, p.data.length);
                    remoteId = p.arg0;
                    send(out, A_OKAY, localId, remoteId, new byte[0]);
                    break;
                case A_CLSE:
                    if (remoteId != 0) send(out, A_CLSE, localId, remoteId, new byte[0]);
                    return new String(buf.toByteArray(), StandardCharsets.UTF_8);
                default:
                    break;
            }
        }
    }

    @Override
    public void close() {
        try { socket.close(); } catch (IOException ignored) {}
    }

    private static void send(OutputStream o, int command, int arg0, int arg1, byte[] data) throws IOException {
        byte[] h = new byte[24];
        Bytes.putIntLE(h, 0, command);
        Bytes.putIntLE(h, 4, arg0);
        Bytes.putIntLE(h, 8, arg1);
        Bytes.putIntLE(h, 12, data.length);
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        Bytes.putIntLE(h, 16, sum);
        Bytes.putIntLE(h, 20, ~command);
        o.write(Bytes.concat(h, data));
        o.flush();
    }

    private static Packet receive(InputStream i) throws IOException {
        byte[] h = Bytes.readFully(i, 24);
        Packet p = new Packet();
        p.command = Bytes.getIntLE(h, 0);
        p.arg0 = Bytes.getIntLE(h, 4);
        p.arg1 = Bytes.getIntLE(h, 8);
        int len = Bytes.getIntLE(h, 12);
        int magic = Bytes.getIntLE(h, 20);
        if (magic != ~p.command) throw new IOException("bad adb packet magic");
        if (len < 0 || len > MAX_PAYLOAD) throw new IOException("bad adb payload " + len);
        p.data = len == 0 ? new byte[0] : Bytes.readFully(i, len);
        return p;
    }
}
