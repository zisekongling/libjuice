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

## 还没做

- 在真机 / 跨设备上实测打洞（目前只测了同机回环）。
- libjuice 只是 ICE 层；加密（DTLS）、可靠传输（SCTP/KCP）、身份认证要另外接。
- 接入 ReBiliClient 还没开始。
