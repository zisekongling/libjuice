# Android 构建说明（本 fork）

本仓库是 [paullouisageneau/libjuice](https://github.com/paullouisageneau/libjuice) 的 fork，当前基于上游 **v1.7.6**（commit `933814f`）。
增加这个说明和 `scripts/build-android.ps1`，用于交叉编译 Android 产物（最低到 **API 19 / Android 4.4**）。

## 为什么要单独说明 NDK

- NDK **r27 起最低只支持 API 21**（`meta/platforms.json` 里 `min: 21`），拿它编不出 API 19 的产物。
- 要 API 19 必须用 **NDK r25c 或更早**（本机用的是 r25c，位于 `D:\Tools\ndk\android-ndk-r25c`）。
- 64 位 ABI（`arm64-v8a`、`x86_64`）的 Android 最低 API 就是 21，所以只有 32 位 ABI 能到 19。

## 一键构建

```powershell
# 需要 NDK r25c；默认找 D:\Tools\ndk\android-ndk-r25c，也可用 -Ndk 指定
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-android.ps1

# 只编某几个 ABI
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-android.ps1 -Abis armeabi-v7a,arm64-v8a
```

可选参数：

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-Ndk <dir>` | `D:\Tools\ndk\android-ndk-r25c` | NDK 根目录 |
| `-Abis` | `arm64-v8a,armeabi-v7a,x86,x86_64` | 要构建的 ABI，逗号分隔 |
| `-Server` | 关 | 是否编入内置 STUN/TURN 服务端（客户端用不到，默认 `-DNO_SERVER=ON` 裁剪） |
| `-OutDir` | `dist\android` | 产物输出目录 |

脚本优先使用 Android SDK 自带的 CMake 3.22.1 和 Ninja，Release 构建，带
`-ffunction-sections -fdata-sections` 与 `-Wl,--gc-sections -Wl,--strip-all`。

## 产物（v1.7.6，NDK r25c）

| ABI | API | `libjuice.so` | `libjuice-static.a` | `libjuice_jni.so` |
| --- | --- | --- | --- | --- |
| arm64-v8a | 21 | 138,184 B | 1,193,538 B | 172,920 B |
| armeabi-v7a | 19 | 101,576 B | 730,770 B | 125,480 B |
| x86 | 19 | 134,820 B | 673,006 B | 163,348 B |
| x86_64 | 21 | 139,840 B | 1,097,826 B | 172,448 B |

产物目录结构：

```
dist/android/
  build-info.json                 # 版本、NDK、各 ABI 的 API/大小/SHA-256
  include/juice/juice.h
  <abi>/libjuice.so
  <abi>/libjuice-static.a
  <abi>/libjuice_jni.so             # JNI 封装，见下
```

`build-info.json` 里带每个 `.so` 的 SHA-256，方便接入时校验。

## 已做的静态校验

用 NDK 自带的 `llvm-readelf` 和 ELF 解析脚本核对过：

- `.note.android.ident`：armeabi-v7a / x86 为 `api_level=19 ndk=r25c`；arm64-v8a / x86_64 为 `api_level=21 ndk=r25c`。
- 类型都是 `ET_DYN`（共享库），SONAME 为 `libjuice.so`。
- 导出 `juice_*` 符号 26 个；`NEEDED` 只有 `libm.so / libdl.so / libc.so`。
- 未定义符号只有 libc/pthread/m/dl 的基础函数（socket、poll、pthread_*、getaddrinfo 等），
  没有 `recvmmsg`、`getrandom` 之类 API 21+ 才有的符号。

## JNI 封装（`libjuice_jni.so`）

`CMakeLists.txt` 里有 `JUICE_JNI` 选项（默认 OFF，不影响上游构建），
`scripts/build-android.ps1` 会自动打开它并编出 `libjuice_jni.so`。
Java 侧源码在 `java/org/libjuice/`，原生实现在 `jni/juice_jni.c`。

最小用法：

```java
static { System.loadLibrary("juice_jni"); }

JuiceConfig cfg = new JuiceConfig();          // 默认不配 STUN；公网打洞要自己设 stunServerHost/Port，需要中继再填 turnServers
JuiceAgent agent = new JuiceAgent(cfg, new JuiceCallback() {
    @Override public void onLocalCandidate(String candidate) { remote.addRemoteCandidate(candidate); }
    @Override public void onGatheringDone() { remote.setRemoteGatheringDone(); }
    @Override public void onStateChanged(int state) { /* 5 = JUICE_STATE_COMPLETED */ }
    @Override public void onReceive(byte[] data) { /* 对端发来的数据报 */ }
});
agent.setRemoteDescription(remote.getLocalDescription());
agent.gatherCandidates();
// 连接完成后：
agent.send(bytes);                 // 一次发送一个数据报，建议 ≤ 4000 字节
agent.close();
```

- 回调在 libjuice 的工作线程上触发（默认 `CONCURRENCY_POLL`），Java 回调里不要做重活。
- `getSelectedCandidates()` 返回 `String[2]`（本地、远端 SDP），`getSelectedAddresses()` 返回 `String[2]`（本地、远端 `ip:port`）。
- `close()` 可重复调用，会等 libjuice 内部线程退出后才返回；关闭后再调其他方法抛 `IllegalStateException`。

### 自测

`scripts/build-android-test.ps1` 用 Android SDK 命令行工具（不依赖 Gradle）打一个回环自测 APK：
同一个进程里起两个 `JuiceAgent`，交换 SDP、收集候选、建立连接，然后双向发数据校验。
测试源码在 `android-test/`。

已在模拟器上实测通过（Debug 包，CheckJNI 开启，无 JNI 警告）：

| 模拟器 | Android | ABI | 结果 |
| --- | --- | --- | --- |
| poc21 | 5.0（API 21） | x86 | PASS：A→B 12 字节、B→A 1000 字节均一致 |
| poc19 | 4.4（API 19） | x86 | PASS：同上 |

注意：34.0.0 的 `d8` 处理 javac 21 生成的匿名内部类会内部崩溃，脚本里 `d8` 用的是 36.0.0。

### 跨设备打洞 / 稳定性测试 App（`juice-nat-test.apk`）

同一个构建脚本打出的是可装机的测试 App（包名 `org.libjuice.test`，Activity 需要 API 21+）：

```powershell
.\scripts\build-android-test.ps1 -Abi arm64-v8a -OutDir build-android\test-app\arm64-v8a
# 产物：build-android\test-app\arm64-v8a\juice-nat-test.apk
```

三种模式（界面里切换，也可用 `am start` 的 extra `mode=manual|signal|loop` 指定）：

- `manual`：A 点「收集本地 SDP」→ 二维码 / 复制 → B 扫码或粘贴并「设置对方 SDP」；B 再把自己的 SDP 给 A。libjuice 是非 trickle，必须等 `gathering done` 之后再交换 SDP。
- `signal`：填 HTTP 信令服务器地址和房间号，点「加入并开始」。两台设备进同一个房间自动配对（先到的是 peer 1，后到的是 peer 2），之后信令服务器只转发 SDP，不碰数据面。勾「自动重连」后失败会 800ms 重建 agent 并重新走信令，对端收到新 SDP 会重启会话。
- `loop`：同进程回环自测（不需要对端）。

信令服务器（Python 3 标准库，只走 TCP，UDP 被禁的 VPS 也能跑）：

```bash
python scripts/signal-server.py --port 8080 --apk build-android/test-app/arm64-v8a/juice-nat-test.apk
# GET / 健康检查；GET /apk 直接下载 APK；POST /post 与 GET /poll 转发 SDP
```

两台手机都能访问到这个地址即可（公网 VPS，或同一 Wi-Fi 下的电脑 LAN IP）。进 App 后填 `http://<地址>:8080`、房间号，选 STUN（默认 `stun.cloudflare.com:3478`；纯局域网测试填 `none` 只留 host 候选），点「加入并开始」。连上（COMPLETED）后自动开始收发：默认每包 1000 字节、每秒 200 包（约 1.6 Mbps），可改。

统计每秒刷新到界面并写入 CSV：`getExternalFilesDir("stats")/juice-MMdd-HHmmss.csv`（API 21 是 `/data/data/org.libjuice.test/files/`，API 30+ 是 `/sdcard/Android/data/org.libjuice.test/files/stats/`）。也可以 `adb logcat -s JuiceNatTest:I` 看 `STATS` / `FINAL` 行。字段含义：

| 字段 | 含义 |
| --- | --- |
| `tx=a/b` | 成功 send 次数 / 尝试 send 次数 |
| `err` | `send()` 返回 -1 的次数 |
| `rx` / `uniq` | 收到的数据报 / 去重后的数据 seq 数 |
| `dup` / `ooo` / `bad` / `stale` | 重复 / 乱序 / 格式错 / 旧会话包 |
| `maxSeq` / `missing` | 最大已见 seq / 缺口数及百分比（只统计收到的范围） |
| `rtt=cur/min/max` | PING/PONG 往返时延（ms） |
| `sess` / `fail` / `reconn` / `reconnMs` | 完成次数 / 失败次数 / 重连成功次数 / 重连耗时（当前/最大） |

本机模拟器实测（2026-12-16，Debug 包）：

| 设备 | Android | ABI | 场景 | 结果 |
| --- | --- | --- | --- | --- |
| emulator-5554 | 14（API 34） | x86_64 | 同机双实例 + 信令（无 STUN） | 双方 COMPLETED；p1 tx 7568 = p2 rx 7568；p2 tx 7884、p1 退出前 rx 7556；missing 0%；RTT 1ms；sess=1 |
| poc21 | 5.0（API 21） | x86 | 同机双实例 + 信令（无 STUN） | 双方 COMPLETED；p1 tx 4494 = p2 rx 4494；p2 tx 4914、p1 rx 4483；missing 0%；RTT 0–1ms；sess=1 |
| poc21 | 5.0（API 21） | x86 | loop 回环 | PASS |

以上只验证了同一台模拟器内的两个实例经 host 候选互通，**不是跨 NAT 验证**。模拟器踩坑：API 34 镜像开机后可能只有 `lo`，需 `adb root; cmd wifi connect-network AndroidWifi open`（或 `svc wifi enable` 后手动连）才有 `wlan0`；模拟器访问宿主机 `10.0.2.2` 不通时用 `adb reverse tcp:8080 tcp:8080` 并填 `http://127.0.0.1:8080`；同一设备起两个实例要 `am start -f 0x18000000`。

真机跨 NAT 测试还缺：两台手机（各装对应 ABI 的 APK）+ 一个跑 `signal-server.py` 的可达地址。对称 NAT 需要 TURN，而目前只有走 TCP 的 VPS 信令，跑不了 TURN。

## 还没做

- 在真机 / 跨设备上实测打洞（目前只测了同机回环和同机双实例）。
- libjuice 只是 ICE 层；加密（DTLS）、可靠传输（SCTP/KCP）、身份认证要另外接。
- 接入 ReBiliClient 还没开始。
