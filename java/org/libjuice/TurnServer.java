package org.libjuice;

/** TURN 服务器配置。 */
public final class TurnServer {

    public final String host;
    public final int port;
    public final String username;
    public final String password;

    public TurnServer(String host, int port, String username, String password) {
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port 超出范围: " + port);
        }
        if (username == null) {
            throw new IllegalArgumentException("username 不能为空");
        }
        if (password == null) {
            throw new IllegalArgumentException("password 不能为空");
        }
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
    }
}
