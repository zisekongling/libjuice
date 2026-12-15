/*
 * Android JNI wrapper for libjuice (https://github.com/paullouisageneau/libjuice).
 *
 * 把 libjuice 的 ICE Agent 暴露成 org.libjuice.JuiceAgent。
 * 编译目标：libjuice_jni.so（静态链接 libjuice-static，不依赖 libjuice.so）。
 *
 * 线程模型：libjuice 的回调（状态变化 / 候选 / 收集完成 / 收到数据）都从它自己的
 * 内部线程（POLL 模式是 conn_poll 的共享线程）进来，不是发起调用的 Java 线程。
 * 所以回调里用 AttachCurrentThread 拿到 JNIEnv，回调结束后如果线程是我们挂上去的就
 * DetachCurrentThread，避免给 libjuice 的线程留下未释放的 JNI 附着。
 *
 * 生命周期：Java 侧的 handle 指向 jni_ctx_t。nativeDestroy 先调 juice_destroy
 * （它会 join 内部线程，返回后不会再有任何回调），再删全局引用、释放 ctx。
 */

#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "juice/juice.h"

#ifndef JUICE_JNI_VERSION
#define JUICE_JNI_VERSION "unknown"
#endif

typedef struct jni_ctx {
    JavaVM *vm;
    juice_agent_t *agent;
    jobject callback; /* 全局引用，指向 Java 的 JuiceCallback 实现 */
    jmethodID on_state;
    jmethodID on_candidate;
    jmethodID on_gathering_done;
    jmethodID on_receive;
} jni_ctx_t;

static JavaVM *g_vm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

/* ------------------------------------------------------------------------- */
/* 线程附着与回调                                                             */
/* ------------------------------------------------------------------------- */

static JNIEnv *get_env(jni_ctx_t *ctx, bool *attached) {
    JNIEnv *env = NULL;
    *attached = false;
    if (!ctx || !ctx->vm) {
        return NULL;
    }
    jint ret = (*ctx->vm)->GetEnv(ctx->vm, (void **)&env, JNI_VERSION_1_6);
    if (ret == JNI_OK) {
        return env;
    }
    if (ret != JNI_EDETACHED) {
        return NULL;
    }
#if defined(__ANDROID__)
    /* Android NDK 的 jni.h 把第二个参数声明成 JNIEnv**，桌面 JDK 是 void**。 */
    jint attach = (*ctx->vm)->AttachCurrentThread(ctx->vm, &env, NULL);
#else
    jint attach = (*ctx->vm)->AttachCurrentThread(ctx->vm, (void **)&env, NULL);
#endif
    if (attach != JNI_OK) {
        return NULL;
    }
    *attached = true;
    return env;
}

static void release_env(jni_ctx_t *ctx, bool attached) {
    if (attached && ctx && ctx->vm) {
        (*ctx->vm)->DetachCurrentThread(ctx->vm);
    }
}

/* 回调里 Java 代码抛的异常不能穿过 JNI 边界，这里清掉，避免 ART 直接 abort。 */
static void clear_pending_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
}

static void cb_state_changed(juice_agent_t *agent, juice_state_t state, void *user_ptr) {
    (void)agent;
    jni_ctx_t *ctx = (jni_ctx_t *)user_ptr;
    bool attached = false;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) {
        return;
    }
    (*env)->CallVoidMethod(env, ctx->callback, ctx->on_state, (jint)state);
    clear_pending_exception(env);
    release_env(ctx, attached);
}

static void cb_candidate(juice_agent_t *agent, const char *sdp, void *user_ptr) {
    (void)agent;
    jni_ctx_t *ctx = (jni_ctx_t *)user_ptr;
    if (!sdp) {
        return;
    }
    bool attached = false;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) {
        return;
    }
    jstring jsdp = (*env)->NewStringUTF(env, sdp);
    if (jsdp) {
        (*env)->CallVoidMethod(env, ctx->callback, ctx->on_candidate, jsdp);
        (*env)->DeleteLocalRef(env, jsdp);
        clear_pending_exception(env);
    } else {
        clear_pending_exception(env);
    }
    release_env(ctx, attached);
}

static void cb_gathering_done(juice_agent_t *agent, void *user_ptr) {
    (void)agent;
    jni_ctx_t *ctx = (jni_ctx_t *)user_ptr;
    bool attached = false;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) {
        return;
    }
    (*env)->CallVoidMethod(env, ctx->callback, ctx->on_gathering_done);
    clear_pending_exception(env);
    release_env(ctx, attached);
}

static void cb_recv(juice_agent_t *agent, const char *data, size_t size, void *user_ptr) {
    (void)agent;
    jni_ctx_t *ctx = (jni_ctx_t *)user_ptr;
    if (!data || size == 0 || size > 0x7fffffffU) {
        return;
    }
    bool attached = false;
    JNIEnv *env = get_env(ctx, &attached);
    if (!env) {
        return;
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)size);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)size, (const jbyte *)data);
        if (!(*env)->ExceptionCheck(env)) {
            (*env)->CallVoidMethod(env, ctx->callback, ctx->on_receive, arr);
        }
        (*env)->DeleteLocalRef(env, arr);
        clear_pending_exception(env);
    } else {
        clear_pending_exception(env);
    }
    release_env(ctx, attached);
}

/* ------------------------------------------------------------------------- */
/* 小工具                                                                     */
/* ------------------------------------------------------------------------- */

static char *dup_jstring(JNIEnv *env, jstring s) {
    if (!s) {
        return NULL;
    }
    const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
    if (!utf) {
        return NULL;
    }
    size_t len = strlen(utf);
    char *copy = (char *)malloc(len + 1);
    if (copy) {
        memcpy(copy, utf, len + 1);
    }
    (*env)->ReleaseStringUTFChars(env, s, utf);
    return copy;
}

static char *dup_string_element(JNIEnv *env, jobjectArray arr, jsize index) {
    jstring element = (jstring)(*env)->GetObjectArrayElement(env, arr, index);
    if (!element) {
        return NULL;
    }
    char *copy = dup_jstring(env, element);
    (*env)->DeleteLocalRef(env, element);
    return copy;
}

static void free_turn_servers(juice_turn_server_t *servers, int count) {
    if (!servers) {
        return;
    }
    for (int i = 0; i < count; ++i) {
        free((void *)servers[i].host);
        free((void *)servers[i].username);
        free((void *)servers[i].password);
    }
    free(servers);
}

static jobjectArray new_string_pair(JNIEnv *env, const char *first, const char *second) {
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    if (!str_cls) {
        return NULL;
    }
    jobjectArray arr = (*env)->NewObjectArray(env, 2, str_cls, NULL);
    (*env)->DeleteLocalRef(env, str_cls);
    if (!arr) {
        return NULL;
    }
    jstring s1 = (*env)->NewStringUTF(env, first);
    jstring s2 = (*env)->NewStringUTF(env, second);
    if (s1) {
        (*env)->SetObjectArrayElement(env, arr, 0, s1);
        (*env)->DeleteLocalRef(env, s1);
    }
    if (s2) {
        (*env)->SetObjectArrayElement(env, arr, 1, s2);
        (*env)->DeleteLocalRef(env, s2);
    }
    if (!s1 || !s2) {
        clear_pending_exception(env);
        return NULL;
    }
    return arr;
}

/* ------------------------------------------------------------------------- */
/* 生命周期                                                                   */
/* ------------------------------------------------------------------------- */

JNIEXPORT jlong JNICALL Java_org_libjuice_JuiceAgent_nativeCreate(
        JNIEnv *env, jclass clazz,
        jstring stun_host, jint stun_port, jstring bind_address,
        jint port_begin, jint port_end, jint concurrency_mode,
        jobjectArray turn_hosts, jintArray turn_ports,
        jobjectArray turn_usernames, jobjectArray turn_passwords,
        jobject callback) {
    (void)clazz;

    if (!g_vm || !callback) {
        return 0;
    }
    if (stun_port < 0 || stun_port > 65535 ||
        port_begin < 0 || port_begin > 65535 ||
        port_end < 0 || port_end > 65535) {
        return 0;
    }
    if (concurrency_mode < JUICE_CONCURRENCY_MODE_POLL ||
        concurrency_mode > JUICE_CONCURRENCY_MODE_THREAD) {
        return 0;
    }

    jni_ctx_t *ctx = (jni_ctx_t *)calloc(1, sizeof(jni_ctx_t));
    if (!ctx) {
        return 0;
    }
    ctx->vm = g_vm;
    ctx->callback = (*env)->NewGlobalRef(env, callback);
    if (!ctx->callback) {
        free(ctx);
        return 0;
    }

    jclass cb_class = (*env)->GetObjectClass(env, callback);
    if (!cb_class) {
        goto fail;
    }
    ctx->on_state = (*env)->GetMethodID(env, cb_class, "onStateChanged", "(I)V");
    if (!ctx->on_state) {
        (*env)->DeleteLocalRef(env, cb_class);
        goto fail;
    }
    ctx->on_candidate = (*env)->GetMethodID(env, cb_class, "onLocalCandidate", "(Ljava/lang/String;)V");
    if (!ctx->on_candidate) {
        (*env)->DeleteLocalRef(env, cb_class);
        goto fail;
    }
    ctx->on_gathering_done = (*env)->GetMethodID(env, cb_class, "onGatheringDone", "()V");
    if (!ctx->on_gathering_done) {
        (*env)->DeleteLocalRef(env, cb_class);
        goto fail;
    }
    ctx->on_receive = (*env)->GetMethodID(env, cb_class, "onReceive", "([B)V");
    (*env)->DeleteLocalRef(env, cb_class);
    if (!ctx->on_receive) {
        goto fail;
    }

    /* TURN 服务器数组（可以为空） */
    int turn_count = 0;
    juice_turn_server_t *servers = NULL;
    if (turn_hosts) {
        turn_count = (*env)->GetArrayLength(env, turn_hosts);
    }
    if (turn_count > 0) {
        if (!turn_ports || !turn_usernames || !turn_passwords ||
            (*env)->GetArrayLength(env, turn_ports) != turn_count ||
            (*env)->GetArrayLength(env, turn_usernames) != turn_count ||
            (*env)->GetArrayLength(env, turn_passwords) != turn_count) {
            goto fail;
        }
        servers = (juice_turn_server_t *)calloc((size_t)turn_count, sizeof(juice_turn_server_t));
        if (!servers) {
            goto fail;
        }
        jint *ports = (*env)->GetIntArrayElements(env, turn_ports, NULL);
        if (!ports) {
            free_turn_servers(servers, turn_count);
            goto fail;
        }
        bool bad = false;
        for (int i = 0; i < turn_count; ++i) {
            if (ports[i] < 0 || ports[i] > 65535) {
                bad = true;
                break;
            }
            servers[i].port = (uint16_t)ports[i];
            servers[i].host = dup_string_element(env, turn_hosts, i);
            servers[i].username = dup_string_element(env, turn_usernames, i);
            servers[i].password = dup_string_element(env, turn_passwords, i);
            if (!servers[i].host || !servers[i].username || !servers[i].password) {
                bad = true;
                break;
            }
        }
        (*env)->ReleaseIntArrayElements(env, turn_ports, ports, JNI_ABORT);
        if (bad) {
            free_turn_servers(servers, turn_count);
            goto fail;
        }
    }

    juice_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.concurrency_mode = (juice_concurrency_mode_t)concurrency_mode;
    cfg.stun_server_port = (uint16_t)stun_port;
    cfg.turn_servers = servers;
    cfg.turn_servers_count = turn_count;
    cfg.local_port_range_begin = (uint16_t)port_begin;
    cfg.local_port_range_end = (uint16_t)port_end;
    cfg.cb_state_changed = cb_state_changed;
    cfg.cb_candidate = cb_candidate;
    cfg.cb_gathering_done = cb_gathering_done;
    cfg.cb_recv = cb_recv;
    cfg.user_ptr = ctx;

    if (stun_host) {
        cfg.stun_server_host = (*env)->GetStringUTFChars(env, stun_host, NULL);
        if (!cfg.stun_server_host) {
            free_turn_servers(servers, turn_count);
            goto fail;
        }
    }
    if (bind_address) {
        cfg.bind_address = (*env)->GetStringUTFChars(env, bind_address, NULL);
        if (!cfg.bind_address) {
            if (cfg.stun_server_host) {
                (*env)->ReleaseStringUTFChars(env, stun_host, cfg.stun_server_host);
            }
            free_turn_servers(servers, turn_count);
            goto fail;
        }
    }

    /* juice_create 会把配置里的字符串和 TURN 数组都复制一份，之后就可以释放。 */
    ctx->agent = juice_create(&cfg);

    if (cfg.stun_server_host) {
        (*env)->ReleaseStringUTFChars(env, stun_host, cfg.stun_server_host);
    }
    if (cfg.bind_address) {
        (*env)->ReleaseStringUTFChars(env, bind_address, cfg.bind_address);
    }
    free_turn_servers(servers, turn_count);

    if (!ctx->agent) {
        goto fail;
    }
    return (jlong)(intptr_t)ctx;

fail:
    if (ctx->callback) {
        (*env)->DeleteGlobalRef(env, ctx->callback);
    }
    free(ctx);
    return 0;
}

JNIEXPORT void JNICALL Java_org_libjuice_JuiceAgent_nativeDestroy(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx) {
        return;
    }
    /* juice_destroy 会 join 内部线程；返回后不会再有任何回调使用 ctx。 */
    if (ctx->agent) {
        juice_destroy(ctx->agent);
        ctx->agent = NULL;
    }
    if (ctx->callback) {
        (*env)->DeleteGlobalRef(env, ctx->callback);
        ctx->callback = NULL;
    }
    free(ctx);
}

/* ------------------------------------------------------------------------- */
/* ICE 操作                                                                   */
/* ------------------------------------------------------------------------- */

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeGatherCandidates(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return JUICE_ERR_INVALID;
    }
    return juice_gather_candidates(ctx->agent);
}

JNIEXPORT jstring JNICALL Java_org_libjuice_JuiceAgent_nativeGetLocalDescription(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return NULL;
    }
    char buf[JUICE_MAX_SDP_STRING_LEN];
    if (juice_get_local_description(ctx->agent, buf, sizeof(buf)) != JUICE_ERR_SUCCESS) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeSetRemoteDescription(
        JNIEnv *env, jclass clazz, jlong handle, jstring sdp) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent || !sdp) {
        return JUICE_ERR_INVALID;
    }
    const char *utf = (*env)->GetStringUTFChars(env, sdp, NULL);
    if (!utf) {
        return JUICE_ERR_INVALID;
    }
    int ret = juice_set_remote_description(ctx->agent, utf);
    (*env)->ReleaseStringUTFChars(env, sdp, utf);
    return ret;
}

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeAddRemoteCandidate(
        JNIEnv *env, jclass clazz, jlong handle, jstring candidate) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent || !candidate) {
        return JUICE_ERR_INVALID;
    }
    const char *utf = (*env)->GetStringUTFChars(env, candidate, NULL);
    if (!utf) {
        return JUICE_ERR_INVALID;
    }
    int ret = juice_add_remote_candidate(ctx->agent, utf);
    (*env)->ReleaseStringUTFChars(env, candidate, utf);
    return ret;
}

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeSetRemoteGatheringDone(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return JUICE_ERR_INVALID;
    }
    return juice_set_remote_gathering_done(ctx->agent);
}

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeSend(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray data, jint offset, jint length) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent || !data || offset < 0 || length < 0) {
        return JUICE_ERR_INVALID;
    }
    jsize total = (*env)->GetArrayLength(env, data);
    if (offset > total || length > total - offset) {
        return JUICE_ERR_INVALID;
    }
    if (length == 0) {
        return juice_send(ctx->agent, "", 0);
    }
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) {
        return JUICE_ERR_INVALID;
    }
    int ret = juice_send(ctx->agent, (const char *)(bytes + offset), (size_t)length);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return ret;
}

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeGetState(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return JUICE_STATE_FAILED;
    }
    return (jint)juice_get_state(ctx->agent);
}

JNIEXPORT jobjectArray JNICALL Java_org_libjuice_JuiceAgent_nativeGetSelectedCandidates(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return NULL;
    }
    char local[JUICE_MAX_CANDIDATE_SDP_STRING_LEN];
    char remote[JUICE_MAX_CANDIDATE_SDP_STRING_LEN];
    if (juice_get_selected_candidates(ctx->agent, local, sizeof(local), remote, sizeof(remote)) !=
        JUICE_ERR_SUCCESS) {
        return NULL;
    }
    return new_string_pair(env, local, remote);
}

JNIEXPORT jobjectArray JNICALL Java_org_libjuice_JuiceAgent_nativeGetSelectedAddresses(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return NULL;
    }
    char local[JUICE_MAX_ADDRESS_STRING_LEN];
    char remote[JUICE_MAX_ADDRESS_STRING_LEN];
    if (juice_get_selected_addresses(ctx->agent, local, sizeof(local), remote, sizeof(remote)) !=
        JUICE_ERR_SUCCESS) {
        return NULL;
    }
    return new_string_pair(env, local, remote);
}

JNIEXPORT jint JNICALL Java_org_libjuice_JuiceAgent_nativeSetIceTcpMode(
        JNIEnv *env, jclass clazz, jlong handle, jint mode) {
    (void)env;
    (void)clazz;
    jni_ctx_t *ctx = (jni_ctx_t *)(intptr_t)handle;
    if (!ctx || !ctx->agent) {
        return JUICE_ERR_INVALID;
    }
    if (mode != JUICE_ICE_TCP_MODE_NONE && mode != JUICE_ICE_TCP_MODE_ACTIVE) {
        return JUICE_ERR_INVALID;
    }
    return juice_set_ice_tcp_mode(ctx->agent, (juice_ice_tcp_mode_t)mode);
}

/* ------------------------------------------------------------------------- */
/* 全局设置                                                                   */
/* ------------------------------------------------------------------------- */

JNIEXPORT void JNICALL Java_org_libjuice_JuiceAgent_nativeSetLogLevel(
        JNIEnv *env, jclass clazz, jint level) {
    (void)env;
    (void)clazz;
    if (level < JUICE_LOG_LEVEL_VERBOSE || level > JUICE_LOG_LEVEL_NONE) {
        return;
    }
    juice_set_log_level((juice_log_level_t)level);
}

JNIEXPORT jstring JNICALL Java_org_libjuice_JuiceAgent_nativeGetVersion(
        JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, JUICE_JNI_VERSION);
}
