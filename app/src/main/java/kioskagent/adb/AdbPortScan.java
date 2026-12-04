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

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 무선 디버깅 연결 자리(포트)를 mDNS 없이 찾는다 — 이 기기 안(127.0.0.1)의 임시 포트 범위를 훑어, 열린 자리에 CNXN을 보내
 * STLS로 답하는 곳(adbd TLS)을 고른다.
 * <p>
 * 왜: 연결 자리는 보통 mDNS(`_adb-tls-connect._tcp`)로 찾는데, 기기의 mdnsd가 한 번 내려갔다 뜨면 adbd가 알린 이름이 사라져
 * 다시 안 보인다(12-03 에뮬레이터 13 — 페어링은 됐는데 연결 자리를 끝내 못 찾음 · 실제 기기에서도 「무선 디버깅을 껐다 켜라」로
 * 알려진 현상). adbd TLS는 포트 0으로 열어 커널 임시 범위(보통 32768–60999)에서 자리를 받으므로 그 범위만 본다.
 * 닫힌 자리는 이 기기 안이라 곧바로 거절돼 몇 초면 끝난다.
 */
public final class AdbPortScan {

    private static final int THREADS = 24;
    private static final int CONNECT_TIMEOUT_MS = 150;

    private AdbPortScan() {}

    /** 찾으면 그 포트, 못 찾으면 -1. {@code budgetMs} 안에 끝낸다. */
    public static int findTlsPort(long budgetMs) {
        int[] range = ephemeralRange();
        final int from = range[0], to = range[1];
        final AtomicInteger next = new AtomicInteger(from);
        final AtomicInteger found = new AtomicInteger(-1);
        final long deadline = System.currentTimeMillis() + budgetMs;
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        for (int t = 0; t < THREADS; t++) {
            pool.execute(() -> {
                int port;
                while (found.get() < 0 && System.currentTimeMillis() < deadline && (port = next.getAndIncrement()) <= to) {
                    if (!isOpen(port)) continue;
                    if (AdbShell.answersStls("127.0.0.1", port, 1000, 1500)) {
                        found.compareAndSet(-1, port);
                    }
                }
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(budgetMs + 3000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pool.shutdownNow();
        return found.get();
    }

    private static boolean isOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 커널 임시 포트 범위 — 못 읽으면 리눅스 기본값. */
    private static int[] ephemeralRange() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/sys/net/ipv4/ip_local_port_range"))) {
            String[] parts = r.readLine().trim().split("\\s+");
            int lo = Integer.parseInt(parts[0]), hi = Integer.parseInt(parts[1]);
            if (lo >= 1024 && hi <= 65535 && lo < hi) return new int[]{lo, hi};
        } catch (Exception ignored) {
            // 아래 기본값
        }
        return new int[]{32768, 60999};
    }
}
