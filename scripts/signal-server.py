#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
极简 HTTP 信令服务器（仅 Python 3 标准库，走 TCP，不需要 UDP）。

用途：给 Juice NAT Test App 的两个端（peer 1 / peer 2）互相投递 ICE SDP。
房间只是内存里的一个信箱：一端 POST 自己的 SDP，就追加到另一端的信箱里；
另一端用长轮询 GET /poll 取走。

接口：
  GET  /join?room=NAME                  -> {"peer": 1|2}；房间满了返回 409
  POST /post?room=NAME&peer=N  (body=SDP) -> {"ok": true}，投递给另一端
  GET  /poll?room=NAME&peer=N&after=SEQ&timeout=10 -> {"messages":[{"seq":..,"data":".."}]}
  GET  /apk                             -> 下发测试 APK（存在时）
  GET  /                                -> 健康检查

用法：
  python scripts/signal-server.py --port 8080
  python scripts/signal-server.py --port 8080 --apk build-android/test-app/juice-nat-test.apk
"""
import argparse
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

MAX_BOX = 20


class Room:
    def __init__(self):
        self.cond = threading.Condition()
        self.peers = {}          # peer -> 加入时间
        self.box = {1: [], 2: []}
        self.seq = {1: 0, 2: 0}
        self.last_poll = {1: 0.0, 2: 0.0}


ROOMS = {}
ROOMS_LOCK = threading.Lock()


def get_room(name):
    with ROOMS_LOCK:
        r = ROOMS.get(name)
        if r is None:
            r = ROOMS[name] = Room()
        return r


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    apk_path = None

    def log_message(self, fmt, *args):
        sys_log("%s %s" % (self.address_string(), fmt % args))

    def _send(self, code, obj=None, raw=None, ctype="application/json; charset=utf-8"):
        if raw is None:
            raw = json.dumps(obj if obj is not None else {}, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _query(self):
        u = urlparse(self.path)
        return u.path, {k: v[0] for k, v in parse_qs(u.query).items()}

    def do_GET(self):
        path, q = self._query()
        if path == "/":
            with ROOMS_LOCK:
                names = list(ROOMS.keys())
            self._send(200, {"ok": True, "rooms": names})
            return
        if path == "/join":
            name = q.get("room", "").strip()
            if not name:
                self._send(400, {"error": "missing room"})
                return
            room = get_room(name)
            with room.cond:
                peer = None
                if q.get("peer") in ("1", "2") and q["peer"] in room.peers:
                    peer = int(q["peer"])          # 显式重占自己的号
                    room.box[peer] = []
                else:
                    for p in (1, 2):
                        if p not in room.peers:
                            peer = p
                            break
                if peer is None:
                    self._send(409, {"error": "room full (use another room name)"})
                    return
                room.peers[peer] = time.time()
                self._send(200, {"peer": peer, "room": name})
                sys_log("room=%s peer=%d joined" % (name, peer))
            return
        if path == "/poll":
            name = q.get("room", "")
            try:
                peer = int(q.get("peer", "0"))
                after = int(q.get("after", "0"))
                timeout = min(float(q.get("timeout", "10")), 30.0)
            except ValueError:
                self._send(400, {"error": "bad params"})
                return
            if peer not in (1, 2) or not name:
                self._send(400, {"error": "bad params"})
                return
            room = get_room(name)
            deadline = time.time() + timeout
            msgs = []
            with room.cond:
                room.last_poll[peer] = time.time()
                while True:
                    msgs = [m for m in room.box[peer] if m["seq"] > after]
                    remaining = deadline - time.time()
                    if msgs or remaining <= 0:
                        break
                    room.cond.wait(remaining)
            self._send(200, {"messages": msgs[:50]})
            return
        if path == "/apk":
            p = self.apk_path
            if not p or not os.path.isfile(p):
                self._send(404, {"error": "apk not found"})
                return
            with open(p, "rb") as f:
                raw = f.read()
            self._send(200, raw=raw, ctype="application/vnd.android.package-archive")
            return
        self._send(404, {"error": "not found"})

    def do_POST(self):
        path, q = self._query()
        if path != "/post":
            self._send(404, {"error": "not found"})
            return
        name = q.get("room", "")
        try:
            peer = int(q.get("peer", "0"))
            n = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send(400, {"error": "bad params"})
            return
        if peer not in (1, 2) or not name or n <= 0 or n > 65536:
            self._send(400, {"error": "bad params"})
            return
        body = self.rfile.read(n).decode("utf-8", "replace").strip()
        if not body:
            self._send(400, {"error": "empty body"})
            return
        room = get_room(name)
        other = 3 - peer
        with room.cond:
            room.seq[other] += 1
            seq = room.seq[other]
            room.box[other].append({"seq": seq, "data": body})
            if len(room.box[other]) > MAX_BOX:
                del room.box[other][:-MAX_BOX]
            room.cond.notify_all()
        self._send(200, {"ok": True, "seq": seq, "to": other})
        sys_log("room=%s from peer=%d -> peer=%d seq=%d (%d chars)" % (name, peer, other, seq, len(body)))


def sys_log(msg):
    print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--apk", default="")
    a = ap.parse_args()
    if a.apk:
        Handler.apk_path = os.path.abspath(a.apk)
    srv = ThreadingHTTPServer((a.host, a.port), Handler)
    srv.daemon_threads = True
    sys_log("signal server listening on http://%s:%d  apk=%s" % (a.host, a.port, Handler.apk_path or "-"))
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()


if __name__ == "__main__":
    main()
