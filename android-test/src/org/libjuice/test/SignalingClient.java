package org.libjuice.test;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * 极简 HTTP 信令客户端，对应 scripts/signal-server.py：
 * join 拿 peer 号（1/2），post 提交自己的 SDP，poll 长轮询拿对方的 SDP。
 */
final class SignalingClient {
    static final class Msg {
        final long seq;
        final String data;

        Msg(long seq, String data) {
            this.seq = seq;
            this.data = data;
        }
    }

    private final String base;

    SignalingClient(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    int join(String room) throws IOException {
        String body = http("GET", "/join?room=" + enc(room), null, 10000);
        try {
            return new JSONObject(body).getInt("peer");
        } catch (JSONException e) {
            throw new IOException("join 返回格式错误: " + body);
        }
    }

    void post(String room, int peer, String sdp) throws IOException {
        http("POST", "/post?room=" + enc(room) + "&peer=" + peer, sdp.getBytes("UTF-8"), 15000);
    }

    List<Msg> poll(String room, int peer, long after, int timeoutSec) throws IOException {
        String body = http("GET", "/poll?room=" + enc(room) + "&peer=" + peer
                + "&after=" + after + "&timeout=" + timeoutSec, null, (timeoutSec + 10) * 1000);
        List<Msg> out = new ArrayList<Msg>();
        try {
            JSONArray arr = new JSONObject(body).optJSONArray("messages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject m = arr.getJSONObject(i);
                    out.add(new Msg(m.getLong("seq"), m.getString("data")));
                }
            }
        } catch (JSONException e) {
            throw new IOException("poll 返回格式错误: " + e);
        }
        return out;
    }

    private static String enc(String s) throws IOException {
        return URLEncoder.encode(s, "UTF-8");
    }

    private String http(String method, String path, byte[] body, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setRequestMethod(method);
            c.setRequestProperty("Connection", "close");
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                c.setFixedLengthStreamingMode(body.length);
                OutputStream os = c.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                }
                is.close();
            }
            String text = new String(bo.toByteArray(), "UTF-8");
            if (code != 200) {
                throw new IOException("HTTP " + code + ": " + text);
            }
            return text;
        } finally {
            c.disconnect();
        }
    }
}
