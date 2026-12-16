package org.libjuice.test;

import java.util.concurrent.atomic.AtomicLong;

/** 一次测试的全部计数器（跨会话累计，重连不清零）。 */
final class TestStats {
    // ---- 发送端 ----
    final AtomicLong txAttempt = new AtomicLong();
    final AtomicLong txSent = new AtomicLong();
    final AtomicLong txErrors = new AtomicLong();
    final AtomicLong txBytes = new AtomicLong();

    // ---- 接收端 ----
    final AtomicLong rxPackets = new AtomicLong();   // 所有校验通过的 DATA 包（含重复）
    final AtomicLong rxUnique = new AtomicLong();    // 去重后的 DATA 包
    final AtomicLong rxBytes = new AtomicLong();
    final AtomicLong rxDup = new AtomicLong();
    final AtomicLong rxOoo = new AtomicLong();       // 乱序到达（不是当前最大 seq）
    final AtomicLong rxBad = new AtomicLong();       // 头/长度/负载校验失败
    final AtomicLong rxStale = new AtomicLong();     // 落后窗口太多的迟到包
    final AtomicLong rxMaxSeq = new AtomicLong(-1);

    // ---- RTT（PING/PONG） ----
    final AtomicLong rttLast = new AtomicLong(-1);
    final AtomicLong rttMin = new AtomicLong(Long.MAX_VALUE);
    final AtomicLong rttMax = new AtomicLong(0);
    final AtomicLong rttSum = new AtomicLong(0);
    final AtomicLong rttCount = new AtomicLong(0);

    // ---- ICE 会话 ----
    final AtomicLong sessionsCompleted = new AtomicLong();
    final AtomicLong iceFailures = new AtomicLong();
    final AtomicLong reconnects = new AtomicLong();       // 失败后再次 COMPLETED 的次数
    final AtomicLong reconnectMsSum = new AtomicLong();
    final AtomicLong reconnectMsCount = new AtomicLong();
    final AtomicLong reconnectMsMax = new AtomicLong();

    /** 按已见最大 seq 估算的「至今仍缺」的包数；迟到补上的包会让它减小。 */
    long missing() {
        long m = rxMaxSeq.get();
        if (m < 0) return 0;
        long miss = (m + 1) - rxUnique.get();
        return miss < 0 ? 0 : miss;
    }

    double missingPct() {
        long m = rxMaxSeq.get();
        if (m < 0) return 0;
        long total = m + 1;
        return total <= 0 ? 0 : (100.0 * missing() / total);
    }

    long rttAvg() {
        long c = rttCount.get();
        return c == 0 ? -1 : rttSum.get() / c;
    }

    void resetRtt() {
        rttLast.set(-1);
        rttMin.set(Long.MAX_VALUE);
        rttMax.set(0);
        rttSum.set(0);
        rttCount.set(0);
    }
}
