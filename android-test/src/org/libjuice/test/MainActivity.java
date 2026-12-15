package org.libjuice.test;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

import org.libjuice.JuiceAgent;
import org.libjuice.JuiceCallback;
import org.libjuice.JuiceConfig;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * JNI 封装的回环自测：同一个进程里起两个 JuiceAgent，只靠本机 host 候选完成 ICE，
 * 然后双向互发数据。结果写 logcat（tag: JuiceJniTest）并显示在界面上。
 */
public class MainActivity extends Activity {

    private static final String TAG = "JuiceJniTest";

    private TextView text;
    private final StringBuilder lines = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        text = new TextView(this);
        text.setTextSize(11f);
        text.setText("running...");
        setContentView(text);
        new Thread(new Runnable() {
            @Override
            public void run() {
                runTest();
            }
        }, "juice-jni-test").start();
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        synchronized (lines) {
            lines.append(msg).append('\n');
        }
    }

    private static String stateName(int s) {
        switch (s) {
            case JuiceAgent.STATE_DISCONNECTED: return "DISCONNECTED";
            case JuiceAgent.STATE_GATHERING: return "GATHERING";
            case JuiceAgent.STATE_CONNECTING: return "CONNECTING";
            case JuiceAgent.STATE_CONNECTED: return "CONNECTED";
            case JuiceAgent.STATE_COMPLETED: return "COMPLETED";
            case JuiceAgent.STATE_FAILED: return "FAILED";
            default: return "UNKNOWN(" + s + ")";
        }
    }

    /** 一个对端：把本地候选直接喂给另一个对端，模拟"信令已经打通"。 */
    private final class Peer implements JuiceCallback {
        final String name;
        volatile JuiceAgent agent;
        volatile Peer other;
        volatile int lastState = JuiceAgent.STATE_DISCONNECTED;
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch received = new CountDownLatch(1);
        volatile byte[] lastData;

        Peer(String name) {
            this.name = name;
        }

        @Override
        public void onStateChanged(int state) {
            lastState = state;
            log("[" + name + "] state=" + stateName(state));
            if (state == JuiceAgent.STATE_COMPLETED || state == JuiceAgent.STATE_FAILED) {
                connected.countDown();
            }
        }

        @Override
        public void onLocalCandidate(String candidate) {
            log("[" + name + "] candidate: " + candidate);
            other.agent.addRemoteCandidate(candidate);
        }

        @Override
        public void onGatheringDone() {
            log("[" + name + "] gathering done");
            other.agent.setRemoteGatheringDone();
        }

        @Override
        public void onReceive(byte[] data) {
            lastData = data;
            received.countDown();
            log("[" + name + "] received " + data.length + " bytes");
        }
    }

    private void runTest() {
        JuiceAgent a = null;
        JuiceAgent b = null;
        boolean pass = false;
        String detail = "";
        try {
            log("version=" + JuiceAgent.getVersion());

            Peer pa = new Peer("A");
            Peer pb = new Peer("B");
            JuiceConfig cfg = new JuiceConfig();
            cfg.concurrencyMode = JuiceConfig.CONCURRENCY_POLL;

            pa.agent = a = new JuiceAgent(cfg, pa);
            pb.agent = b = new JuiceAgent(cfg, pb);
            pa.other = pb;
            pb.other = pa;

            String sdpA = a.getLocalDescription();
            String sdpB = b.getLocalDescription();
            log("sdpA=" + sdpA);
            log("sdpB=" + sdpB);

            log("A setRemoteDescription rc=" + a.setRemoteDescription(sdpB));
            log("B setRemoteDescription rc=" + b.setRemoteDescription(sdpA));
            log("A gather rc=" + a.gatherCandidates());
            log("B gather rc=" + b.gatherCandidates());

            boolean okA = pa.connected.await(20, TimeUnit.SECONDS);
            boolean okB = pb.connected.await(20, TimeUnit.SECONDS);
            log("connected A=" + okA + " state=" + stateName(pa.lastState)
                    + " B=" + okB + " state=" + stateName(pb.lastState));
            if (pa.lastState != JuiceAgent.STATE_COMPLETED
                    || pb.lastState != JuiceAgent.STATE_COMPLETED) {
                throw new IllegalStateException("ICE 未完成 A=" + stateName(pa.lastState)
                        + " B=" + stateName(pb.lastState));
            }

            log("A selected candidates=" + Arrays.toString(a.getSelectedCandidates()));
            log("A selected addresses=" + Arrays.toString(a.getSelectedAddresses()));
            log("B selected addresses=" + Arrays.toString(b.getSelectedAddresses()));

            // 1) A -> B 文本
            byte[] m1 = "hello-from-A".getBytes(StandardCharsets.UTF_8);
            log("A send rc=" + a.send(m1));
            if (!pb.received.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("B 没收到第一条");
            }
            if (!Arrays.equals(m1, pb.lastData)) {
                throw new IllegalStateException("B 收到的内容不一致");
            }
            log("PASS step1 A->B " + m1.length + " bytes");

            // 2) B -> A 二进制 1000 字节
            byte[] m2 = new byte[1000];
            for (int i = 0; i < m2.length; i++) {
                m2[i] = (byte) (i * 31 + 7);
            }
            log("B send rc=" + b.send(m2));
            if (!pa.received.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("A 没收到第二条");
            }
            if (!Arrays.equals(m2, pa.lastData)) {
                throw new IllegalStateException("A 收到的内容不一致");
            }
            log("PASS step2 B->A " + m2.length + " bytes");

            pass = true;
            detail = "PASS";
        } catch (Throwable t) {
            detail = "FAIL: " + t;
            Log.e(TAG, "test failed", t);
            log("EXCEPTION: " + t);
        } finally {
            if (a != null) a.close();
            if (b != null) b.close();
            log("closed");
        }

        final String result = detail;
        Log.i(TAG, "RESULT: " + result);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                synchronized (lines) {
                    text.setText(lines.toString() + "\nRESULT: " + result);
                }
            }
        });
    }
}
