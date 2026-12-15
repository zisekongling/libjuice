package org.libjuice;

/**
 * libjuice ICE Agent 的 Java 封装（Android，JNI）。
 *
 * <p>典型用法（两端的信令由调用方自己通过 HTTPS/WebSocket 交换）：
 * <pre>
 * JuiceAgent agent = new JuiceAgent(config, callback);
 * String localSdp = agent.getLocalDescription();   // 发给对端
 * agent.setRemoteDescription(remoteSdp);           // 收到对端 SDP 后设置
 * agent.gatherCandidates();                        // 之后 onLocalCandidate 会陆续回调
 * // 对端候选：agent.addRemoteCandidate(candidate)
 * // 连接进入 STATE_COMPLETED 后即可 send / onReceive
 * agent.close();
 * </pre>
 *
 * <p>libjuice 只负责打洞并建立一条（不可靠、不加密的）UDP 数据通道；加密、可靠有序、
 * 断点续传都要在它之上自己实现。
 *
 * <p>回调来自 libjuice 内部线程；除 {@link #close()} 外的方法不要在回调线程里长时间阻塞。
 */
public final class JuiceAgent implements AutoCloseable {

    static {
        System.loadLibrary("juice_jni");
    }

    // ---- 状态，与 juice_state_t 一一对应 ----
    public static final int STATE_DISCONNECTED = 0;
    public static final int STATE_GATHERING = 1;
    public static final int STATE_CONNECTING = 2;
    public static final int STATE_CONNECTED = 3;
    public static final int STATE_COMPLETED = 4;
    public static final int STATE_FAILED = 5;

    // ---- 返回码，与 JUICE_ERR_* 一一对应 ----
    public static final int ERR_SUCCESS = 0;
    public static final int ERR_INVALID = -1;
    public static final int ERR_FAILED = -2;
    public static final int ERR_NOT_AVAIL = -3;
    public static final int ERR_IGNORED = -4;
    public static final int ERR_AGAIN = -5;
    public static final int ERR_TOO_LARGE = -6;

    // ---- ICE-TCP 模式 ----
    public static final int ICE_TCP_NONE = 0;
    public static final int ICE_TCP_ACTIVE = 1;

    // ---- 日志级别，与 juice_log_level_t 一一对应 ----
    public static final int LOG_VERBOSE = 0;
    public static final int LOG_DEBUG = 1;
    public static final int LOG_INFO = 2;
    public static final int LOG_WARN = 3;
    public static final int LOG_ERROR = 4;
    public static final int LOG_FATAL = 5;
    public static final int LOG_NONE = 6;

    private volatile long handle;

    /**
     * 创建一个 ICE Agent。
     *
     * @throws IllegalStateException native 创建失败（参数非法或内存不足）
     */
    public JuiceAgent(JuiceConfig config, JuiceCallback callback) {
        if (config == null) {
            throw new NullPointerException("config");
        }
        if (callback == null) {
            throw new NullPointerException("callback");
        }
        TurnServer[] turns = config.turnServers;
        int n = turns == null ? 0 : turns.length;
        String[] hosts = new String[n];
        int[] ports = new int[n];
        String[] usernames = new String[n];
        String[] passwords = new String[n];
        for (int i = 0; i < n; i++) {
            TurnServer t = turns[i];
            if (t == null) {
                throw new IllegalArgumentException("turnServers[" + i + "] 为 null");
            }
            hosts[i] = t.host;
            ports[i] = t.port;
            usernames[i] = t.username;
            passwords[i] = t.password;
        }
        long h = nativeCreate(
                config.stunServerHost, config.stunServerPort, config.bindAddress,
                config.localPortRangeBegin, config.localPortRangeEnd, config.concurrencyMode,
                hosts, ports, usernames, passwords, callback);
        if (h == 0) {
            throw new IllegalStateException("juice_create 失败（检查配置或内存）");
        }
        this.handle = h;
    }

    /** 开始收集本地候选；结果通过 {@link JuiceCallback#onLocalCandidate} 与 onGatheringDone 回调。 */
    public int gatherCandidates() {
        return nativeGatherCandidates(requireHandle());
    }

    /** 取本地 SDP（含 ufrag/pwd），失败返回 null。必须在 gatherCandidates 之前取。 */
    public String getLocalDescription() {
        return nativeGetLocalDescription(requireHandle());
    }

    /** 设置对端 SDP。 */
    public int setRemoteDescription(String sdp) {
        if (sdp == null) {
            return ERR_INVALID;
        }
        return nativeSetRemoteDescription(requireHandle(), sdp);
    }

    /** 添加一条对端候选（SDP 字符串，即 onLocalCandidate 回调里给的那条）。 */
    public int addRemoteCandidate(String candidate) {
        if (candidate == null) {
            return ERR_INVALID;
        }
        return nativeAddRemoteCandidate(requireHandle(), candidate);
    }

    /** 告诉 ICE 对端候选已经收集完。 */
    public int setRemoteGatheringDone() {
        return nativeSetRemoteGatheringDone(requireHandle());
    }

    /** 发送一个数据报（整包）。 */
    public int send(byte[] data) {
        if (data == null) {
            return ERR_INVALID;
        }
        return send(data, 0, data.length);
    }

    /** 发送 data[offset, offset+length) 这一段。返回 0 成功，负数为 ERR_*。 */
    public int send(byte[] data, int offset, int length) {
        if (data == null || offset < 0 || length < 0 || offset > data.length - length) {
            return ERR_INVALID;
        }
        return nativeSend(requireHandle(), data, offset, length);
    }

    /** 当前状态，取值 STATE_*。 */
    public int getState() {
        return nativeGetState(requireHandle());
    }

    /** 已选中的候选对 {local, remote}（SDP 格式）；尚未选出时返回 null。 */
    public String[] getSelectedCandidates() {
        return nativeGetSelectedCandidates(requireHandle());
    }

    /** 已选中的地址对 {local, remote}（如 "1.2.3.4:5678"）；尚未选出时返回 null。 */
    public String[] getSelectedAddresses() {
        return nativeGetSelectedAddresses(requireHandle());
    }

    /** 设置 ICE-TCP 模式，取值 ICE_TCP_*。 */
    public int setIceTcpMode(int mode) {
        return nativeSetIceTcpMode(requireHandle(), mode);
    }

    /** 关闭并释放 native 资源；可重复调用。 */
    @Override
    public void close() {
        long h;
        synchronized (this) {
            h = handle;
            handle = 0;
        }
        if (h != 0) {
            nativeDestroy(h);
        }
    }

    /** 全局设置 libjuice 日志级别，取值 LOG_*。 */
    public static void setLogLevel(int level) {
        nativeSetLogLevel(level);
    }

    /** JNI 封装对应的 libjuice 版本号。 */
    public static String getVersion() {
        return nativeGetVersion();
    }

    private long requireHandle() {
        long h = handle;
        if (h == 0) {
            throw new IllegalStateException("agent 已关闭");
        }
        return h;
    }

    // ---- native ----

    private static native long nativeCreate(
            String stunHost, int stunPort, String bindAddress,
            int portBegin, int portEnd, int concurrencyMode,
            String[] turnHosts, int[] turnPorts, String[] turnUsers, String[] turnPasswords,
            JuiceCallback callback);

    private static native void nativeDestroy(long handle);

    private static native int nativeGatherCandidates(long handle);

    private static native String nativeGetLocalDescription(long handle);

    private static native int nativeSetRemoteDescription(long handle, String sdp);

    private static native int nativeAddRemoteCandidate(long handle, String candidate);

    private static native int nativeSetRemoteGatheringDone(long handle);

    private static native int nativeSend(long handle, byte[] data, int offset, int length);

    private static native int nativeGetState(long handle);

    private static native String[] nativeGetSelectedCandidates(long handle);

    private static native String[] nativeGetSelectedAddresses(long handle);

    private static native int nativeSetIceTcpMode(long handle, int mode);

    private static native void nativeSetLogLevel(int level);

    private static native String nativeGetVersion();
}
