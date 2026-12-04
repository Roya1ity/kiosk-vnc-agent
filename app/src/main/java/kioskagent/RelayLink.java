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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.net.ssl.SSLSocket;

/**
 * 중계기와 맺은 연결 하나. 줄 규약 코드(대기 연결 · 데이터 연결)는 in() · out()만 본다.
 *
 * 보통은 443(리버스 프록시) 위 WebSocket(`GET <relayWsPath>`)으로 붙는다 — 매장 망이 443만 열어 둬도 되고 서버에
 * 새 구멍을 뚫지 않아도 된다. 그때 in()은 받은 바이너리 프레임 내용을 이어 붙인 바이트, out()은 쓸 때마다 가린(mask)
 * 바이너리 프레임 하나다. WS 경로가 비어 있으면(옛 방식) TLS 소켓을 그대로 쓴다.
 */
public final class RelayLink implements Closeable {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final SSLSocket sock;
    private final InputStream in;
    private final OutputStream out;

    private RelayLink(SSLSocket sock, InputStream in, OutputStream out) {
        this.sock = sock;
        this.in = in;
        this.out = out;
    }

    static RelayLink raw(SSLSocket s) throws IOException {
        return new RelayLink(s, s.getInputStream(), s.getOutputStream());
    }

    /** TLS 손잡기를 마친 소켓 위에서 WebSocket 손잡기까지 한다. */
    static RelayLink websocket(SSLSocket s, String host, String path) throws IOException {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        OutputStream rawOut = s.getOutputStream();
        InputStream rawIn = s.getInputStream();
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "User-Agent: kiosk-vnc-agent/" + BuildConfig.VERSION_NAME + "\r\n\r\n";
        rawOut.write(req.getBytes(StandardCharsets.US_ASCII));
        rawOut.flush();

        // 응답 머리는 한 바이트씩 — 뒤에 붙어 온 프레임을 미리 읽어 버리지 않게
        ByteArrayOutputStream h = new ByteArrayOutputStream(256);
        int last = 0;
        while (true) {
            int b = rawIn.read();
            if (b < 0) throw new IOException("ws: closed during handshake");
            h.write(b);
            if (h.size() > 8192) throw new IOException("ws: header too long");
            last = (last << 8) | b;
            if (last == 0x0d0a0d0a) break;
        }
        String head = h.toString("ISO-8859-1");
        int eol = head.indexOf('\r');
        String status = eol > 0 ? head.substring(0, eol) : head;
        if (!status.startsWith("HTTP/1.1 101")) throw new IOException("ws: " + status);
        String want;
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            want = Base64.encodeToString(d, Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IOException(e);
        }
        boolean ok = false;
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")
                    && line.substring(c + 1).trim().equals(want)) {
                ok = true;
            }
        }
        if (!ok) throw new IOException("ws: bad accept");
        WsOut out = new WsOut(rawOut);
        return new RelayLink(s, new WsIn(rawIn, out), out);
    }

    public InputStream in() {
        return in;
    }

    public OutputStream out() {
        return out;
    }

    public void setSoTimeout(int ms) throws SocketException {
        sock.setSoTimeout(ms);
    }

    @Override
    public void close() {
        if (out instanceof WsOut) ((WsOut) out).closeFrame();
        try { sock.close(); } catch (IOException ignored) {}
    }

    // ── WebSocket 프레임 ─────────────────────────────────────────

    /** 쓸 때마다 가린 바이너리 프레임 하나(RFC 6455 — 클라이언트는 늘 가린다). 여러 스레드가 써도 프레임이 섞이지 않게 묶는다. */
    static final class WsOut extends OutputStream {
        private final OutputStream raw;
        private final SecureRandom rnd = new SecureRandom();
        private final byte[] mask = new byte[4];
        private boolean closed;

        WsOut(OutputStream raw) {
            this.raw = raw;
        }

        synchronized void frame(int opcode, byte[] b, int off, int len) throws IOException {
            if (closed) throw new IOException("ws closed");
            int hl = len < 126 ? 2 : len < 65536 ? 4 : 10;
            byte[] buf = new byte[hl + 4 + len];
            buf[0] = (byte) (0x80 | opcode);
            if (len < 126) {
                buf[1] = (byte) (0x80 | len);
            } else if (len < 65536) {
                buf[1] = (byte) (0x80 | 126);
                buf[2] = (byte) (len >>> 8);
                buf[3] = (byte) len;
            } else {
                buf[1] = (byte) (0x80 | 127);
                long l = len;
                for (int i = 0; i < 8; i++) buf[9 - i] = (byte) (l >>> (8 * i));
            }
            rnd.nextBytes(mask);
            System.arraycopy(mask, 0, buf, hl, 4);
            int p = hl + 4;
            for (int i = 0; i < len; i++) buf[p + i] = (byte) (b[off + i] ^ mask[i & 3]);
            raw.write(buf);
            raw.flush();
        }

        @Override
        public void write(int b) throws IOException {
            frame(0x2, new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len > 0) frame(0x2, b, off, len);
        }

        @Override
        public void flush() throws IOException {
            synchronized (this) {
                if (!closed) raw.flush();
            }
        }

        /** 끝낸다는 프레임(1000) — 실패해도 그만이다. */
        synchronized void closeFrame() {
            if (closed) return;
            try {
                frame(0x8, new byte[]{0x03, (byte) 0xe8}, 0, 2);
            } catch (IOException ignored) {
            }
            closed = true;
        }
    }

    /** 받은 데이터 프레임 내용을 이어 붙인 바이트. ping엔 pong을 돌려주고, 끝 프레임이 오면 -1. */
    static final class WsIn extends InputStream {
        private final InputStream raw;
        private final WsOut out;
        private final byte[] one = new byte[1];
        private final byte[] mask = new byte[4];
        private long remaining;
        private long pos;
        private boolean masked;
        private boolean eof;

        WsIn(InputStream raw, WsOut out) {
            this.raw = raw;
            this.out = out;
        }

        private int byteOrEof() throws IOException {
            int b = raw.read();
            if (b < 0) throw new EOFException("ws: closed mid-frame");
            return b;
        }

        private void readFully(byte[] b) throws IOException {
            int n = 0;
            while (n < b.length) {
                int r = raw.read(b, n, b.length - n);
                if (r < 0) throw new EOFException("ws: closed mid-frame");
                n += r;
            }
        }

        /** 다음 데이터 프레임 머리까지 읽는다. 연결이 끝났으면 false. */
        private boolean nextDataFrame() throws IOException {
            while (true) {
                int b0 = raw.read();
                if (b0 < 0) return false;
                int b1 = byteOrEof();
                int op = b0 & 0x0f;
                boolean m = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((long) byteOrEof() << 8) | byteOrEof();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | byteOrEof();
                }
                if (m) readFully(mask);
                if (op == 0x0 || op == 0x1 || op == 0x2) {
                    if (len == 0) continue;
                    remaining = len;
                    masked = m;
                    pos = 0;
                    return true;
                }
                // 제어 프레임(내용 125바이트 이하)
                if (len > 125) throw new IOException("ws: bad control frame");
                byte[] payload = new byte[(int) len];
                readFully(payload);
                if (m) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                if (op == 0x8) {
                    out.closeFrame();
                    return false;
                }
                if (op == 0x9) out.frame(0xA, payload, 0, payload.length);
                // 0xA(pong)은 넘긴다
            }
        }

        @Override
        public int read() throws IOException {
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (eof) return -1;
            if (remaining == 0 && !nextDataFrame()) {
                eof = true;
                return -1;
            }
            int n = raw.read(b, off, (int) Math.min(len, remaining));
            if (n < 0) {
                eof = true;
                return -1;
            }
            if (masked) for (int i = 0; i < n; i++) b[off + i] ^= mask[(int) ((pos + i) & 3)];
            pos += n;
            remaining -= n;
            return n;
        }
    }
}
