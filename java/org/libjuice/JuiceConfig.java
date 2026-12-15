package org.libjuice;

/** 创建 {@link JuiceAgent} 用的配置，未赋值的字段使用默认值。 */
public final class JuiceConfig {

    /** 所有连接共享一个内部线程（libjuice 默认）。 */
    public static final int CONCURRENCY_POLL = 0;
    /** 多个连接复用一个 UDP socket。 */
    public static final int CONCURRENCY_MUX = 1;
    /** 每个连接一个线程。 */
    public static final int CONCURRENCY_THREAD = 2;

    /** STUN 服务器地址；null 表示不用 STUN（只能靠本地候选或 TURN）。 */
    public String stunServerHost;
    /** STUN 服务器端口，默认 3478。 */
    public int stunServerPort = 3478;

    /** 绑定地址；null 表示由系统选择（所有网卡）。 */
    public String bindAddress;

    /** 本地端口范围起点（含），0 表示不限制。 */
    public int localPortRangeBegin = 0;
    /** 本地端口范围终点（含），0 表示不限制。 */
    public int localPortRangeEnd = 0;

    /** 并发模式，取值 CONCURRENCY_*。 */
    public int concurrencyMode = CONCURRENCY_POLL;

    /** TURN 服务器列表；可为 null。 */
    public TurnServer[] turnServers;
}
