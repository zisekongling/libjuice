package org.libjuice.test;

import org.libjuice.JuiceAgent;

import java.util.concurrent.locks.LockSupport;

/**
 * 数据面协议（16 字节头，大端）：
 * <pre>
 *  0..1  magic 'J','T'
 *  2     type: 1=DATA, 2=PING, 3=PONG
 *  3     reserved
 *  4..7  seq（DATA 的序号 / PING 的 pingSeq）
 *  8..11 timestamp（PING 发出时的毫秒低 32 位，PONG 原样带回）
 *  12..13 payload length
 *  14..15 reserved
 * </pre>
 * DATA 负载是确定性字节 (seq*31 + i*7 + 0x5A)，接收端逐字节校验，用来发现数据损坏。
 * 丢包/乱序/重复全部靠 seq 在接收端统计。
 */
final class Traffic implements Runnable {
    static final int HDR = 16;
    static final int TYPE_DATA = 1;
    static final int TYPE_PING = 2;
    static final int TYPE_PONG = 3;
    private static final int WIN = 8192;

    private final TestStats st;
    private volatile JuiceAgent agent;
    private volatile boolean running;
    private Thread thread;

    volatile int payloadSize = 1000;
    volatile int pps = 200;

    // 跨会话保持：重连后 seq 继续递增，对端统计才不会把新包误判成重复/丢包
    private long nextSeq = 0;
    private long pingSeq = 0;

    // 接收端滑动窗口：seen[i] == seq + 1 表示收到过，0 表示空
    private final long[] seen = new long[WIN];
    private long maxSeen = -1;

    Traffic(TestStats st) {
        this.st = st;
    }

    synchronized void start(JuiceAgent a) {
        stopInternal();
        this.agent = a;
        running = true;
        thread = new Thread(this, "juice-traffic-tx");
        thread.start();
    }

    synchronized void stop() {
        stopInternal();
    }

    private void stopInternal() {
        running = false;
        Thread t = thread;
        thread = null;
        agent = null;
        if (t != null) {
            t.interrupt();
        }
    }

    @Override
    public void run() {
        JuiceAgent a = agent;
        if (a == null) {
            return;
        }
        int psize = Math.max(1, Math.min(4000 - HDR, payloadSize));
        int rate = Math.max(1, pps);
        byte[] buf = new byte[HDR + psize];
        long start = System.nanoTime();
        long sentThisRun = 0;
        long nextPing = start;
        while (running && agent == a) {
            long due = start + (long) ((double) sentThisRun * 1_000_000_000.0 / rate);
            long now = System.nanoTime();
            if (now < due) {
                LockSupport.parkNanos(Math.min(due - now, 2_000_000L));
                if (!running) {
                    break;
                }
                continue;
            }
            fillData(buf, nextSeq, psize);
            int rc;
            try {
                rc = a.send(buf, 0, buf.length);
            } catch (RuntimeException e) {
                rc = -100;
            }
            st.txAttempt.incrementAndGet();
            if (rc == 0) {
                st.txSent.incrementAndGet();
                st.txBytes.addAndGet(buf.length);
            } else {
                st.txErrors.incrementAndGet();
            }
            nextSeq++;
            sentThisRun++;
            if (now >= nextPing) {
                byte[] ping = new byte[HDR];
                putHeader(ping, TYPE_PING, pingSeq++, (int) (now / 1_000_000L));
                try {
                    a.send(ping, 0, HDR);
                } catch (RuntimeException ignore) {
                }
                nextPing = now + 1_000_000_000L;
            }
            // 落后超过 2 秒（比如线程被挂起）就重新对时，避免醒来后猛发补量
            if (System.nanoTime() - due > 2_000_000_000L) {
                start = System.nanoTime();
                sentThisRun = 0;
            }
        }
    }

    /** 由 JuiceCallback.onReceive 调用（libjuice 线程）。 */
    void onDatagram(byte[] d) {
        if (d == null || d.length < HDR || d[0] != 'J' || d[1] != 'T') {
            st.rxBad.incrementAndGet();
            return;
        }
        int type = d[2] & 0xff;
        long seq = getInt(d, 4) & 0xFFFFFFFFL;
        int ts = getInt(d, 8);
        int len = getShort(d, 12);
        if (type == TYPE_PING) {
            JuiceAgent a = agent;
            if (a != null) {
                byte[] pong = new byte[HDR];
                System.arraycopy(d, 0, pong, 0, HDR);
                pong[2] = (byte) TYPE_PONG;
                try {
                    a.send(pong, 0, HDR);
                } catch (RuntimeException ignore) {
                }
            }
            return;
        }
        if (type == TYPE_PONG) {
            long rtt = ((System.nanoTime() / 1_000_000L) - (ts & 0xFFFFFFFFL)) & 0xFFFFFFFFL;
            st.rttLast.set(rtt);
            st.rttCount.incrementAndGet();
            st.rttSum.addAndGet(rtt);
            while (true) {
                long v = st.rttMax.get();
                if (rtt <= v || st.rttMax.compareAndSet(v, rtt)) {
                    break;
                }
            }
            while (true) {
                long v = st.rttMin.get();
                if (rtt >= v || st.rttMin.compareAndSet(v, rtt)) {
                    break;
                }
            }
            return;
        }
        if (type != TYPE_DATA || len <= 0 || len != d.length - HDR) {
            st.rxBad.incrementAndGet();
            return;
        }
        for (int i = 0; i < len; i++) {
            if (d[HDR + i] != (byte) (seq * 31 + i * 7 + 0x5A)) {
                st.rxBad.incrementAndGet();
                return;
            }
        }
        st.rxPackets.incrementAndGet();
        st.rxBytes.addAndGet(d.length);
        synchronized (this) {
            if (seq > maxSeen) {
                maxSeen = seq;
            }
            if (seq + WIN <= maxSeen) {
                st.rxStale.incrementAndGet();
                return;
            }
            int idx = (int) (seq % WIN);
            if (seen[idx] == seq + 1) {
                st.rxDup.incrementAndGet();
                return;
            }
            seen[idx] = seq + 1;
            st.rxUnique.incrementAndGet();
            if (seq < maxSeen) {
                st.rxOoo.incrementAndGet();
            }
            st.rxMaxSeq.set(maxSeen);
        }
    }

    private static void putHeader(byte[] b, int type, long seq, int ts) {
        b[0] = 'J';
        b[1] = 'T';
        b[2] = (byte) type;
        b[3] = 0;
        putInt(b, 4, (int) seq);
        putInt(b, 8, ts);
        putShort(b, 12, 0);
        putShort(b, 14, 0);
    }

    private static void fillData(byte[] b, long seq, int psize) {
        b[0] = 'J';
        b[1] = 'T';
        b[2] = (byte) TYPE_DATA;
        b[3] = 0;
        putInt(b, 4, (int) seq);
        putInt(b, 8, 0);
        putShort(b, 12, psize);
        putShort(b, 14, 0);
        for (int i = 0; i < psize; i++) {
            b[HDR + i] = (byte) (seq * 31 + i * 7 + 0x5A);
        }
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static int getShort(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }
}
