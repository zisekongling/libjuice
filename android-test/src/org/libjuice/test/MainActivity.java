package org.libjuice.test;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.libjuice.JuiceAgent;
import org.libjuice.JuiceCallback;
import org.libjuice.JuiceConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 跨设备 NAT 打洞 + 稳定性测试 App（libjuice ICE）。
 *
 * 两种连接方式：
 *  - 手动：一端「收集本地SDP」→ 复制 / 二维码 / 另一台扫码或粘贴 → 「设置对方SDP」；
 *  - 信令：连 scripts/signal-server.py，两端加入同一房间，自动交换 SDP，失败自动重连。
 * 连接完成后双向收发带序号的数据报，统计丢包/乱序/重复/RTT/重连。
 *
 * 自动化入口（am start --es mode signal|manual|loop --es server URL --es room R
 *   --ei seconds N --ez auto true）：
 *   - loop：跑 JNI 回环自测（logcat tag JuiceJniTest，RESULT: PASS/FAIL）；
 *   - signal / manual：按 extras 配置并自动开始；seconds>0 时到点输出 FINAL 统计并停止。
 */
public class MainActivity extends Activity {

    private static final String TAG = "JuiceNatTest";
    private static final String TAG_LOOP = "JuiceJniTest";
    private static final int REQ_SCAN = 7;
    private static final int MODE_MANUAL = 0;
    private static final int MODE_SIGNAL = 1;

    // ---- 配置 ----
    private EditText edStun, edSignal, edRoom, edPayload, edPps, edRemote;
    private CheckBox cbAuto;
    // ---- 展示 ----
    private TextView tvStatus, tvLocal, tvStats, tvLog;
    private final StringBuilder logBuf = new StringBuilder();
    private static final int LOG_MAX = 6000;

    // ---- 线程 ----
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(daemon("ice-worker"));
    private final ExecutorService netExec = Executors.newCachedThreadPool(daemon("net"));
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(daemon("sched"));
    private volatile Thread signalingThread;

    // ---- 状态 ----
    private final TestStats stats = new TestStats();
    private final Traffic traffic = new Traffic(stats);
    private volatile Session session;
    private int genCounter;
    private volatile int mode = MODE_MANUAL;
    private volatile String pendingRemote;
    private volatile String lastRemoteSdp;
    private volatile boolean trafficWanted;
    private volatile boolean signalingActive;
    private volatile boolean autoReconnect = true;
    private volatile boolean loopRunning;
    private volatile boolean finished;
    private volatile SignalingClient signaling;
    private volatile int peer;
    private volatile long attemptStartMs;
    private volatile String lastStatus = "就绪";

    private PrintWriter csv;
    private File csvFile;

    // =====================================================================
    // Session：一个 JuiceAgent 的生命周期
    // =====================================================================

    private final class Session implements JuiceCallback {
        final JuiceAgent agent;
        final int gen;
        volatile boolean closed;
        volatile boolean gatheringDone;
        volatile boolean remoteApplied;
        volatile boolean completedOnce;
        volatile int state = JuiceAgent.STATE_DISCONNECTED;
        volatile String localSdp;
        volatile String appliedRemote;

        Session(int gen, JuiceConfig cfg) {
            this.gen = gen;
            this.agent = new JuiceAgent(cfg, this);
            this.localSdp = agent.getLocalDescription();
        }

        @Override
        public void onStateChanged(final int st) {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    handleState(Session.this, st);
                }
            });
        }

        @Override
        public void onLocalCandidate(String candidate) {
            // 非 trickle：候选已在 getLocalDescription 的 SDP 里，这里不逐条转发
        }

        @Override
        public void onGatheringDone() {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    handleGatheringDone(Session.this);
                }
            });
        }

        @Override
        public void onReceive(byte[] data) {
            traffic.onDatagram(data);
        }
    }

    private static ThreadFactory daemon(final String name) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }
        };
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

    // =====================================================================
    // UI
    // =====================================================================

    private static int dp(Context c, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    private TextView label(String text, float sp, boolean mono) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        if (mono) {
            t.setTypeface(Typeface.MONOSPACE);
        }
        t.setTextIsSelectable(true);
        t.setPadding(0, dp(this, 2), 0, dp(this, 2));
        return t;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private EditText edit(String def, int inputType) {
        EditText e = new EditText(this);
        e.setText(def);
        e.setInputType(inputType);
        e.setTextSize(13f);
        e.setSingleLine(true);
        return e;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : views) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            r.addView(v, lp);
        }
        return r;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        JuiceAgent.setLogLevel(JuiceAgent.LOG_WARN);
        buildUi();
        ensureCsv();
        startTicker();
        applyExtras(getIntent());
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(this, 12), dp(this, 8), dp(this, 12), dp(this, 24));
        scroll.addView(col);

        col.addView(label("Juice NAT Test  libjuice " + safeVersion(), 14f, true));
        tvStatus = label("就绪", 13f, true);
        col.addView(tvStatus);

        col.addView(label("STUN（host:port，可留空）", 12f, false));
        edStun = edit("stun.cloudflare.com:3478", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        col.addView(edStun);

        // ---- 手动模式 ----
        col.addView(label("① 手动交换 SDP", 13f, false));
        col.addView(row(
                button("收集本地SDP", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        startManualCollect();
                    }
                }),
                button("复制", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        copyLocal();
                    }
                }),
                button("二维码", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showQr();
                    }
                })));
        tvLocal = label("（本地 SDP 未生成）", 11f, true);
        col.addView(tvLocal);
        edRemote = new EditText(this);
        edRemote.setHint("粘贴对方的 SDP");
        edRemote.setTextSize(12f);
        edRemote.setSingleLine(false);
        edRemote.setMinLines(3);
        edRemote.setMaxLines(5);
        edRemote.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        col.addView(edRemote);
        col.addView(row(
                button("设置对方SDP", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        applyPastedRemote();
                    }
                }),
                button("扫码", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        startActivityForResult(new Intent(MainActivity.this, QrScanActivity.class), REQ_SCAN);
                    }
                })));

        // ---- 信令模式 ----
        col.addView(label("② 信令模式（HTTP 轮询，自动交换 SDP + 断线重连）", 13f, false));
        col.addView(label("信令服务器地址", 12f, false));
        edSignal = edit("http://192.168.1.10:8080", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        col.addView(edSignal);
        col.addView(row(
                label("房间", 12f, false),
                editRoom()));
        col.addView(label("房间名", 12f, false));
        col.addView(row(
                button("加入并开始", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        startSignaling();
                    }
                }),
                button("停止", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        stopAll("用户停止");
                    }
                })));
        cbAuto = new CheckBox(this);
        cbAuto.setText("失败/断线后自动重连（需信令模式）");
        cbAuto.setChecked(true);
        col.addView(cbAuto);

        // ---- 数据面 ----
        col.addView(label("③ 数据面（双向 UDP 打点）", 13f, false));
        LinearLayout cfg = new LinearLayout(this);
        cfg.setOrientation(LinearLayout.HORIZONTAL);
        cfg.addView(label("负载字节 ", 12f, false));
        edPayload = edit("1000", InputType.TYPE_CLASS_NUMBER);
        cfg.addView(edPayload, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cfg.addView(label(" 包/秒 ", 12f, false));
        edPps = edit("200", InputType.TYPE_CLASS_NUMBER);
        cfg.addView(edPps, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(cfg);
        col.addView(row(
                button("开始收发", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        startTraffic();
                    }
                }),
                button("暂停收发", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        trafficWanted = false;
                        traffic.stop();
                        appendLog("traffic paused");
                    }
                }),
                button("重置统计", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        resetStats();
                    }
                })));

        tvStats = label("", 11f, true);
        tvStats.setTextSize(11f);
        col.addView(tvStats);

        col.addView(row(
                button("回环自测（JNI）", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        runLoopback();
                    }
                }),
                button("清空日志", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        synchronized (logBuf) {
                            logBuf.setLength(0);
                        }
                        tvLog.setText("");
                    }
                })));
        tvLog = label("", 10f, true);
        col.addView(tvLog);

        setContentView(scroll);
    }

    private EditText roomEdit;

    private EditText editRoom() {
        if (roomEdit == null) {
            roomEdit = edit("room1", InputType.TYPE_CLASS_TEXT);
            roomEdit.setSingleLine(true);
        }
        return roomEdit;
    }

    private static String safeVersion() {
        try {
            return JuiceAgent.getVersion();
        } catch (Throwable t) {
            return "?";
        }
    }

    private String roomName() {
        return roomEdit == null ? "room1" : roomEdit.getText().toString().trim();
    }

    // =====================================================================
    // 日志 / 统计展示
    // =====================================================================

    private void appendLog(String msg) {
        String pfx = peer > 0 ? ("p" + peer + " ") : "";
        String line = "[" + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "] " + pfx + msg;
        Log.i(TAG, pfx + msg);
        synchronized (logBuf) {
            logBuf.append(line).append('\n');
            if (logBuf.length() > LOG_MAX) {
                logBuf.delete(0, logBuf.length() - LOG_MAX);
            }
        }
        final String text = line;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (tvLog != null) {
                    synchronized (logBuf) {
                        tvLog.setText(logBuf.toString());
                    }
                }
            }
        });
    }

    private void setStatus(final String s) {
        lastStatus = s;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (tvStatus != null) {
                    tvStatus.setText(s);
                }
            }
        });
    }

    private String statsLine() {
        Session s = session;
        int st = s == null ? -1 : s.state;
        long rttMin = stats.rttMin.get();
        long recAvg = stats.reconnectMsCount.get() == 0 ? -1 : stats.reconnectMsSum.get() / stats.reconnectMsCount.get();
        return String.format(Locale.US,
                "peer=%d state=%s tx=%d/%d err=%d txB=%d rx=%d uniq=%d dup=%d ooo=%d bad=%d stale=%d maxSeq=%d missing=%d(%.2f%%) rtt=%d/%d/%dms | sess=%d fail=%d reconn=%d reconnMs=%d/%d",
                peer, st < 0 ? "-" : stateName(st), stats.txSent.get(), stats.txAttempt.get(), stats.txErrors.get(),
                stats.txBytes.get(), stats.rxPackets.get(), stats.rxUnique.get(), stats.rxDup.get(), stats.rxOoo.get(),
                stats.rxBad.get(), stats.rxStale.get(), stats.rxMaxSeq.get(), stats.missing(), stats.missingPct(),
                stats.rttAvg(), rttMin == Long.MAX_VALUE ? -1 : rttMin, stats.rttMax.get(),
                stats.sessionsCompleted.get(), stats.iceFailures.get(), stats.reconnects.get(), recAvg, stats.reconnectMsMax.get());
    }

    private void ensureCsv() {
        try {
            File dir = getExternalFilesDir("stats");
            if (dir == null) {
                dir = getFilesDir();
            }
            if (!dir.exists()) {
                dir.mkdirs();
            }
            csvFile = new File(dir, "juice-" + new SimpleDateFormat("MMdd-HHmmss", Locale.US).format(new Date()) + ".csv");
            csv = new PrintWriter(new OutputStreamWriter(new FileOutputStream(csvFile), StandardCharsets.UTF_8), true);
            csv.println("t_ms,peer,state,txAttempt,txSent,txErr,txBytes,rxPackets,rxUnique,rxDup,rxOoo,rxBad,rxStale,rxMaxSeq,missing,missingPct,rttAvg,rttMin,rttMax,sessions,failures,reconnects,reconnMsAvg,reconnMsMax");
            Log.i(TAG, "CSV=" + csvFile.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "csv open failed", t);
            csv = null;
        }
    }

    private void startTicker() {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                tick();
                ui.postDelayed(this, 1000);
            }
        }, 1000);
    }

    private long t0 = SystemClock.elapsedRealtime();

    private void tick() {
        Session s = session;
        int st = s == null ? -1 : s.state;
        String line = statsLine();
        if (tvStats != null) {
            tvStats.setText(line);
        }
        long rttMin = stats.rttMin.get();
        long recAvg = stats.reconnectMsCount.get() == 0 ? -1 : stats.reconnectMsSum.get() / stats.reconnectMsCount.get();
        if (csv != null) {
            csv.println((SystemClock.elapsedRealtime() - t0) + "," + peer + "," + (st < 0 ? "-" : stateName(st)) + ","
                    + stats.txAttempt.get() + "," + stats.txSent.get() + "," + stats.txErrors.get() + "," + stats.txBytes.get() + ","
                    + stats.rxPackets.get() + "," + stats.rxUnique.get() + "," + stats.rxDup.get() + "," + stats.rxOoo.get() + ","
                    + stats.rxBad.get() + "," + stats.rxStale.get() + "," + stats.rxMaxSeq.get() + ","
                    + stats.missing() + "," + String.format(Locale.US, "%.3f", stats.missingPct()) + ","
                    + stats.rttAvg() + "," + (rttMin == Long.MAX_VALUE ? -1 : rttMin) + "," + stats.rttMax.get() + ","
                    + stats.sessionsCompleted.get() + "," + stats.iceFailures.get() + "," + stats.reconnects.get() + ","
                    + recAvg + "," + stats.reconnectMsMax.get());
        }
        if ((SystemClock.elapsedRealtime() - t0) % 5000 < 1000) {
            Log.i(TAG, "STATS " + line);
        }
    }

    private void resetStats() {
        // 统计对象是 final 字段，这里只把可重置的累计值清零（seq 继续递增，避免对端误判重复）
        stats.txAttempt.set(0);
        stats.txSent.set(0);
        stats.txErrors.set(0);
        stats.txBytes.set(0);
        stats.rxPackets.set(0);
        stats.rxUnique.set(0);
        stats.rxBytes.set(0);
        stats.rxDup.set(0);
        stats.rxOoo.set(0);
        stats.rxBad.set(0);
        stats.rxStale.set(0);
        stats.rxMaxSeq.set(-1);
        stats.resetRtt();
        stats.sessionsCompleted.set(0);
        stats.iceFailures.set(0);
        stats.reconnects.set(0);
        stats.reconnectMsSum.set(0);
        stats.reconnectMsCount.set(0);
        stats.reconnectMsMax.set(0);
        t0 = SystemClock.elapsedRealtime();
        appendLog("stats reset");
    }

    // =====================================================================
    // 手动模式
    // =====================================================================

    private void startManualCollect() {
        mode = MODE_MANUAL;
        signalingActive = false;
        trafficWanted = false;
        traffic.stop();
        pendingRemote = null;
        lastRemoteSdp = null;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                startSession("manual-collect");
            }
        });
    }

    private void applyPastedRemote() {
        final String sdp = edRemote.getText().toString().trim();
        if (sdp.isEmpty()) {
            Toast.makeText(this, "先粘贴对方的 SDP", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingRemote = sdp;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                Session s = session;
                if (s == null || s.closed || s.state == JuiceAgent.STATE_FAILED) {
                    startSession("manual-apply");
                    return;
                }
                if (!s.gatheringDone) {
                    appendLog("等待本地候选收集完成后再应用对方 SDP");
                    return;
                }
                applyRemoteLocked(s, sdp);
            }
        });
    }

    private void copyLocal() {
        Session s = session;
        String sdp = s == null ? null : s.localSdp;
        if (sdp == null || sdp.isEmpty()) {
            Toast.makeText(this, "还没有本地 SDP，先点「收集本地SDP」", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("juice-sdp", sdp));
        Toast.makeText(this, "已复制 " + sdp.length() + " 字符", Toast.LENGTH_SHORT).show();
    }

    private void showQr() {
        Session s = session;
        String sdp = s == null ? null : s.localSdp;
        if (sdp == null || sdp.isEmpty()) {
            Toast.makeText(this, "还没有本地 SDP，先点「收集本地SDP」", Toast.LENGTH_SHORT).show();
            return;
        }
        int size = Math.min(getResources().getDisplayMetrics().widthPixels, dp(this, 640));
        size = Math.max(size, 480);
        Bitmap bmp = QrUtil.encode(sdp, size);
        if (bmp == null) {
            Toast.makeText(this, "SDP 太长或生成失败，请用复制粘贴", Toast.LENGTH_SHORT).show();
            return;
        }
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bmp);
        iv.setAdjustViewBounds(true);
        new AlertDialog.Builder(this).setTitle("让对方扫码（" + sdp.length() + " 字符）").setView(iv)
                .setPositiveButton("关闭", null).show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCAN && resultCode == RESULT_OK && data != null) {
            String text = data.getStringExtra("text");
            if (text != null) {
                edRemote.setText(text.trim());
                Toast.makeText(this, "已扫码，点「设置对方SDP」", Toast.LENGTH_SHORT).show();
            }
        }
    }

    // =====================================================================
    // 信令模式
    // =====================================================================

    private void startSignaling() {
        final String server = edSignal.getText().toString().trim();
        final String room = roomName();
        if (server.isEmpty() || room.isEmpty()) {
            Toast.makeText(this, "填写信令服务器和房间名", Toast.LENGTH_SHORT).show();
            return;
        }
        mode = MODE_SIGNAL;
        autoReconnect = cbAuto.isChecked();
        finished = false;
        pendingRemote = null;
        lastRemoteSdp = null;
        signalingActive = false;
        final SignalingClient sig = new SignalingClient(server);
        signaling = sig;
        setStatus("加入房间 " + room + " …");
        netExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    int p = sig.join(room);
                    peer = p;
                    appendLog("joined room=" + room + " peer=" + p);
                    signalingActive = true;
                    startPollThread(sig, room, p);
                    worker.execute(new Runnable() {
                        @Override
                        public void run() {
                            startSession("signal-join");
                        }
                    });
                } catch (Throwable e) {
                    appendLog("join failed: " + e);
                    setStatus("加入失败: " + e.getMessage());
                }
            }
        });
    }

    private void startPollThread(final SignalingClient sig, final String room, final int p) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long after = 0;
                while (signalingActive && signaling == sig) {
                    try {
                        List<SignalingClient.Msg> msgs = sig.poll(room, p, after, 10);
                        for (SignalingClient.Msg m : msgs) {
                            if (m.seq > after) {
                                after = m.seq;
                            }
                            handleRemoteSdp(m.data);
                        }
                    } catch (Throwable e) {
                        if (!signalingActive || signaling != sig) {
                            break;
                        }
                        appendLog("poll error: " + e.getMessage());
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ie) {
                            break;
                        }
                    }
                }
            }
        }, "signal-poll");
        t.setDaemon(true);
        signalingThread = t;
        t.start();
    }

    private void handleRemoteSdp(String raw) {
        if (raw == null) {
            return;
        }
        final String sdp = raw.trim();
        if (sdp.isEmpty() || sdp.equals(lastRemoteSdp)) {
            return;
        }
        lastRemoteSdp = sdp;
        pendingRemote = sdp;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                Session cur = session;
                if (cur == null || cur.closed) {
                    return;
                }
                if (!cur.gatheringDone) {
                    return; // gather done 时会应用 pendingRemote
                }
                if (cur.remoteApplied) {
                    if (!sdp.equals(cur.appliedRemote)) {
                        appendLog("remote SDP changed -> restart");
                        startSession("remote-restart");
                    }
                } else {
                    applyRemoteLocked(cur, sdp);
                }
            }
        });
    }

    private void stopAll(String reason) {
        finished = true;
        signalingActive = false;
        trafficWanted = false;
        traffic.stop();
        Thread t = signalingThread;
        signalingThread = null;
        if (t != null) {
            t.interrupt();
        }
        worker.execute(new Runnable() {
            @Override
            public void run() {
                closeSession();
            }
        });
        appendLog("stopped: " + reason);
        setStatus("已停止（" + reason + "）");
    }

    // =====================================================================
    // 数据面控制
    // =====================================================================

    private void startTraffic() {
        trafficWanted = true;
        finished = false;
        try {
            traffic.payloadSize = Integer.parseInt(edPayload.getText().toString().trim());
        } catch (NumberFormatException e) {
            traffic.payloadSize = 1000;
        }
        try {
            traffic.pps = Integer.parseInt(edPps.getText().toString().trim());
        } catch (NumberFormatException e) {
            traffic.pps = 200;
        }
        worker.execute(new Runnable() {
            @Override
            public void run() {
                Session s = session;
                if (s != null && s.state == JuiceAgent.STATE_COMPLETED) {
                    traffic.start(s.agent);
                    appendLog("traffic start payload=" + traffic.payloadSize + " pps=" + traffic.pps);
                } else {
                    appendLog("traffic armed: 等 ICE COMPLETED 后自动开始");
                }
            }
        });
    }

    // =====================================================================
    // ICE 生命周期（全部在 worker 线程执行）
    // =====================================================================

    private JuiceConfig buildConfig() {
        JuiceConfig cfg = new JuiceConfig();
        cfg.concurrencyMode = JuiceConfig.CONCURRENCY_POLL;
        String stun = edStun.getText().toString().trim();
        if (stun.equalsIgnoreCase("none") || stun.equalsIgnoreCase("off")) {
            stun = "";
        }
        if (!stun.isEmpty()) {
            int idx = stun.lastIndexOf(':');
            if (idx > 0) {
                cfg.stunServerHost = stun.substring(0, idx);
                try {
                    cfg.stunServerPort = Integer.parseInt(stun.substring(idx + 1));
                } catch (NumberFormatException e) {
                    cfg.stunServerPort = 3478;
                }
            } else {
                cfg.stunServerHost = stun;
                cfg.stunServerPort = 3478;
            }
        }
        return cfg;
    }

    private void closeSession() {
        Session s = session;
        session = null;
        if (s != null) {
            s.closed = true;
            try {
                s.agent.close();
            } catch (Throwable ignore) {
            }
            appendLog("session#" + s.gen + " closed");
        }
    }

    private void startSession(String reason) {
        Session old = session;
        if (old != null) {
            old.closed = true;
            session = null;
            try {
                old.agent.close();
            } catch (Throwable ignore) {
            }
        }
        traffic.stop();
        genCounter++;
        Session s;
        try {
            s = new Session(genCounter, buildConfig());
        } catch (Throwable e) {
            appendLog("create agent failed: " + e);
            setStatus("创建 Agent 失败: " + e.getMessage());
            return;
        }
        session = s;
        attemptStartMs = SystemClock.elapsedRealtime();
        appendLog("session#" + s.gen + " start (" + reason + ") stun=" + edStun.getText().toString().trim()
                + " localSdp=" + (s.localSdp == null ? 0 : s.localSdp.length()) + " chars");
        setStatus("收集候选… (session#" + s.gen + ")");
        try {
            int rc = s.agent.gatherCandidates();
            appendLog("gatherCandidates rc=" + rc);
            if (rc != 0) {
                setStatus("gatherCandidates 失败 rc=" + rc);
            }
        } catch (Throwable e) {
            appendLog("gatherCandidates threw: " + e);
        }
    }

    private void handleGatheringDone(final Session s) {
        if (s != session || s.closed) {
            return;
        }
        s.gatheringDone = true;
        s.localSdp = s.agent.getLocalDescription();
        appendLog("session#" + s.gen + " gathering done, localSdp=" + (s.localSdp == null ? 0 : s.localSdp.length()) + " chars");
        if (s.localSdp != null) {
            appendLog("localSdp: " + s.localSdp.replace("\r\n", " | ").replace("\n", " | "));
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                String sdp = s.localSdp;
                if (tvLocal != null && sdp != null) {
                    tvLocal.setText("本地 SDP（" + sdp.length() + " 字符）已就绪，可复制/二维码/直接粘贴给对端\n"
                            + sdp.substring(0, Math.min(160, sdp.length())) + "…");
                }
            }
        });
        if (mode == MODE_SIGNAL && signalingActive) {
            final SignalingClient sig = signaling;
            final String sdp = s.localSdp;
            final int p = peer;
            final String room = roomName();
            if (sig != null && sdp != null) {
                netExec.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            sig.post(room, p, sdp);
                            appendLog("posted local SDP (" + sdp.length() + " chars)");
                        } catch (Throwable e) {
                            appendLog("post SDP failed: " + e);
                        }
                    }
                });
            }
        }
        String pr = pendingRemote;
        if (pr != null && !pr.isEmpty() && !s.remoteApplied) {
            pendingRemote = null;
            applyRemoteLocked(s, pr);
        }
    }

    private void applyRemoteLocked(Session s, String sdp) {
        if (s != session || s.closed) {
            return;
        }
        if (s.remoteApplied && sdp.equals(s.appliedRemote)) {
            return;
        }
        try {
            int rc = s.agent.setRemoteDescription(sdp);
            s.appliedRemote = sdp;
            s.remoteApplied = true;
            appendLog("session#" + s.gen + " setRemoteDescription rc=" + rc + " (" + sdp.length() + " chars)");
            setStatus("已设置对方 SDP，连接中… (session#" + s.gen + ")");
        } catch (Throwable e) {
            appendLog("setRemoteDescription threw: " + e);
        }
    }

    private void handleState(final Session s, final int st) {
        if (s != session || s.closed) {
            return;
        }
        int prev = s.state;
        s.state = st;
        if (prev == st) {
            return;
        }
        appendLog("session#" + s.gen + " state " + stateName(prev) + " -> " + stateName(st));
        if (st == JuiceAgent.STATE_COMPLETED) {
            long now = SystemClock.elapsedRealtime();
            s.completedOnce = true;
            long n = stats.sessionsCompleted.incrementAndGet();
            if (n > 1) {
                long ms = now - attemptStartMs;
                stats.reconnects.incrementAndGet();
                stats.reconnectMsSum.addAndGet(ms);
                stats.reconnectMsCount.incrementAndGet();
                while (true) {
                    long v = stats.reconnectMsMax.get();
                    if (ms <= v || stats.reconnectMsMax.compareAndSet(v, ms)) {
                        break;
                    }
                }
                appendLog("reconnected #" + stats.reconnects.get() + " in " + ms + " ms");
            }
            String addrs = "?";
            String cands = "?";
            try {
                addrs = Arrays.toString(s.agent.getSelectedAddresses());
                cands = Arrays.toString(s.agent.getSelectedCandidates());
            } catch (Throwable ignore) {
            }
            appendLog("COMPLETED selected addresses=" + addrs);
            appendLog("COMPLETED selected candidates=" + cands);
            setStatus("已连接 session#" + s.gen + " " + addrs);
            if (trafficWanted) {
                traffic.start(s.agent);
                appendLog("traffic start payload=" + traffic.payloadSize + " pps=" + traffic.pps);
            }
        } else if (st == JuiceAgent.STATE_FAILED) {
            stats.iceFailures.incrementAndGet();
            traffic.stop();
            appendLog("ICE FAILED (session#" + s.gen + ")");
            setStatus("ICE 失败（第 " + stats.iceFailures.get() + " 次）");
            if (signalingActive && autoReconnect && !finished) {
                scheduleRestart(s, 800);
            }
        } else if (st == JuiceAgent.STATE_DISCONNECTED) {
            if (s.completedOnce) {
                stats.iceFailures.incrementAndGet();
                traffic.stop();
                appendLog("ICE DISCONNECTED after completed (session#" + s.gen + ")");
                if (signalingActive && autoReconnect && !finished) {
                    scheduleRestart(s, 800);
                }
            }
        }
    }

    private void scheduleRestart(final Session s, long delayMs) {
        scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                worker.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (s == session && signalingActive && autoReconnect && !finished) {
                            startSession("auto-reconnect");
                        }
                    }
                });
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    // =====================================================================
    // 自动化入口
    // =====================================================================

    private void applyExtras(Intent it) {
        if (it == null) {
            return;
        }
        String m = it.getStringExtra("mode");
        String server = it.getStringExtra("server");
        if (server != null) {
            edSignal.setText(server);
        }
        String room = it.getStringExtra("room");
        if (room != null) {
            editRoom().setText(room);
        }
        String stun = it.getStringExtra("stun");
        if (stun != null) {
            edStun.setText(stun);
        }
        int payload = it.getIntExtra("payload", -1);
        if (payload > 0) {
            edPayload.setText(String.valueOf(payload));
        }
        int pps = it.getIntExtra("pps", -1);
        if (pps > 0) {
            edPps.setText(String.valueOf(pps));
        }
        if (it.hasExtra("auto")) {
            cbAuto.setChecked(it.getBooleanExtra("auto", true));
        }
        final int seconds = it.getIntExtra("seconds", 0);
        if ("loop".equals(m)) {
            runLoopback();
            return;
        }
        if ("signal".equals(m)) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    startSignaling();
                    if (seconds > 0) {
                        startTraffic();
                    }
                }
            }, 300);
        } else if ("manual".equals(m)) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    startManualCollect();
                }
            }, 300);
        }
        if (seconds > 0) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    finishRun();
                }
            }, seconds * 1000L);
        }
    }

    private void finishRun() {
        appendLog("FINAL " + statsLine());
        setStatus("测试结束 " + statsLine());
        finished = true;
        signalingActive = false;
        trafficWanted = false;
        traffic.stop();
        Thread t = signalingThread;
        signalingThread = null;
        if (t != null) {
            t.interrupt();
        }
        worker.execute(new Runnable() {
            @Override
            public void run() {
                closeSession();
            }
        });
        if (csv != null) {
            csv.flush();
        }
    }

    // =====================================================================
    // 回环自测（同一进程两个 Agent，验证 JNI 封装本身）
    // =====================================================================

    private final class LoopPeer implements JuiceCallback {
        final String name;
        volatile JuiceAgent agent;
        volatile LoopPeer other;
        volatile int lastState = JuiceAgent.STATE_DISCONNECTED;
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch received = new CountDownLatch(1);
        volatile byte[] lastData;

        LoopPeer(String name) {
            this.name = name;
        }

        @Override
        public void onStateChanged(int state) {
            lastState = state;
            Log.i(TAG_LOOP, "[" + name + "] state=" + stateName(state));
            if (state == JuiceAgent.STATE_COMPLETED || state == JuiceAgent.STATE_FAILED) {
                connected.countDown();
            }
        }

        @Override
        public void onLocalCandidate(String candidate) {
            LoopPeer o = other;
            JuiceAgent oa = o == null ? null : o.agent;
            if (oa != null) {
                oa.addRemoteCandidate(candidate);
            }
        }

        @Override
        public void onGatheringDone() {
            LoopPeer o = other;
            JuiceAgent oa = o == null ? null : o.agent;
            if (oa != null) {
                oa.setRemoteGatheringDone();
            }
        }

        @Override
        public void onReceive(byte[] data) {
            lastData = data;
            received.countDown();
            Log.i(TAG_LOOP, "[" + name + "] received " + data.length + " bytes");
        }
    }

    private void runLoopback() {
        if (loopRunning) {
            return;
        }
        loopRunning = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                loopbackBody();
                loopRunning = false;
            }
        }, "juice-loopback").start();
    }

    private void loopbackBody() {
        JuiceAgent a = null;
        JuiceAgent b = null;
        boolean pass = false;
        String detail;
        try {
            Log.i(TAG_LOOP, "version=" + JuiceAgent.getVersion());
            LoopPeer pa = new LoopPeer("A");
            LoopPeer pb = new LoopPeer("B");
            JuiceConfig cfg = new JuiceConfig();
            cfg.concurrencyMode = JuiceConfig.CONCURRENCY_POLL;
            pa.agent = a = new JuiceAgent(cfg, pa);
            pb.agent = b = new JuiceAgent(cfg, pb);
            pa.other = pb;
            pb.other = pa;

            String sdpA = a.getLocalDescription();
            String sdpB = b.getLocalDescription();
            Log.i(TAG_LOOP, "sdpA=" + sdpA);
            Log.i(TAG_LOOP, "sdpB=" + sdpB);
            Log.i(TAG_LOOP, "A setRemoteDescription rc=" + a.setRemoteDescription(sdpB));
            Log.i(TAG_LOOP, "B setRemoteDescription rc=" + b.setRemoteDescription(sdpA));
            Log.i(TAG_LOOP, "A gather rc=" + a.gatherCandidates());
            Log.i(TAG_LOOP, "B gather rc=" + b.gatherCandidates());

            boolean okA = pa.connected.await(20, TimeUnit.SECONDS);
            boolean okB = pb.connected.await(20, TimeUnit.SECONDS);
            Log.i(TAG_LOOP, "connected A=" + okA + " state=" + stateName(pa.lastState)
                    + " B=" + okB + " state=" + stateName(pb.lastState));
            if (pa.lastState != JuiceAgent.STATE_COMPLETED || pb.lastState != JuiceAgent.STATE_COMPLETED) {
                throw new IllegalStateException("ICE 未完成 A=" + stateName(pa.lastState) + " B=" + stateName(pb.lastState));
            }
            Log.i(TAG_LOOP, "A selected addresses=" + Arrays.toString(a.getSelectedAddresses()));
            Log.i(TAG_LOOP, "B selected addresses=" + Arrays.toString(b.getSelectedAddresses()));

            byte[] m1 = "hello-from-A".getBytes(StandardCharsets.UTF_8);
            Log.i(TAG_LOOP, "A send rc=" + a.send(m1));
            if (!pb.received.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("B 没收到第一条");
            }
            if (!Arrays.equals(m1, pb.lastData)) {
                throw new IllegalStateException("B 收到的内容不一致");
            }
            Log.i(TAG_LOOP, "PASS step1 A->B " + m1.length + " bytes");

            byte[] m2 = new byte[1000];
            for (int i = 0; i < m2.length; i++) {
                m2[i] = (byte) (i * 31 + 7);
            }
            Log.i(TAG_LOOP, "B send rc=" + b.send(m2));
            if (!pa.received.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("A 没收到第二条");
            }
            if (!Arrays.equals(m2, pa.lastData)) {
                throw new IllegalStateException("A 收到的内容不一致");
            }
            Log.i(TAG_LOOP, "PASS step2 B->A " + m2.length + " bytes");
            pass = true;
            detail = "PASS";
        } catch (Throwable t) {
            detail = "FAIL: " + t;
            Log.e(TAG_LOOP, "test failed", t);
        } finally {
            if (a != null) a.close();
            if (b != null) b.close();
            Log.i(TAG_LOOP, "closed");
        }
        Log.i(TAG_LOOP, "RESULT: " + detail);
        appendLog("loopback RESULT: " + detail);
    }

    @Override
    protected void onDestroy() {
        finished = true;
        signalingActive = false;
        trafficWanted = false;
        traffic.stop();
        Thread t = signalingThread;
        signalingThread = null;
        if (t != null) {
            t.interrupt();
        }
        worker.execute(new Runnable() {
            @Override
            public void run() {
                closeSession();
            }
        });
        worker.shutdown();
        netExec.shutdownNow();
        scheduler.shutdownNow();
        if (csv != null) {
            csv.close();
            csv = null;
        }
        super.onDestroy();
    }
}
