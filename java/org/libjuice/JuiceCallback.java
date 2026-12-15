package org.libjuice;

/**
 * libjuice ICE Agent 的回调。所有回调都从 libjuice 的内部线程（不是 Android 主线程）调用，
 * 实现方需要自己切回需要的线程。
 */
public interface JuiceCallback {

    /** 连接状态变化，取值见 {@link JuiceAgent} 的 STATE_* 常量。 */
    void onStateChanged(int state);

    /** 本地收集到一个候选（SDP 格式），需要通过信令发给对端。 */
    void onLocalCandidate(String candidate);

    /** 本地候选收集完成，可以把 {@code setRemoteGatheringDone()} 的结果告诉对端。 */
    void onGatheringDone();

    /** 收到对端发来的一段数据（一个数据报）。 */
    void onReceive(byte[] data);
}
