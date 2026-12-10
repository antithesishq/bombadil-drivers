#include <android/log.h>
#include <jni.h>
// NDK <jni.h> uses JNI_H_ while OpenJDK <jvmti.h> includes its sibling "jni.h"
// guarded by _JAVASOFT_JNI_H_. Keep Android's NDK JNI definitions.
#define _JAVASOFT_JNI_H_
#include <jvmti.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define BOMBADIL_JVMTI_EXPORT __attribute__((visibility("default")))

namespace {

constexpr const char* kLogTag = "BombadilJvmti";
constexpr size_t kMaxPathBytes = 512;
constexpr size_t kMaxPkgBytes = 256;

// One-shot JVMTI breakpoint coverage tables (zero heap allocations, no libc++).
constexpr uint32_t kMaxArmedMethods = 16384;
constexpr size_t kMethodTableCap = 32768;  // power of 2, load factor <= 0.5
constexpr size_t kMaxCovDelta = 4096;

constexpr jint kAccNative = 0x0100;
constexpr jint kAccInterface = 0x0200;
constexpr jint kAccAbstract = 0x0400;

struct MethodSlot {
    uintptr_t key;
    uint32_t block_id;
    uint32_t fired;
};

JavaVM* g_vm = nullptr;
jvmtiEnv* g_jvmti = nullptr;
// GC root keeping the helper DexClassLoader alive for the process lifetime.
jobject g_helper_classloader = nullptr;

char g_dex_path[kMaxPathBytes] = {};
char g_pkg_name[kMaxPkgBytes] = {};
char g_pkg_sig_prefix[kMaxPkgBytes + 4] = {};  // e.g. "Lcom/example/app/"
size_t g_pkg_sig_prefix_len = 0;

bool g_coverage_enabled = false;
bool g_coverage_ready = false;
uint32_t g_armed_count = 0;

int g_bootstrapped = 0;

// Method -> blockId open-addressed hash table (never hold across JVMTI/JNI calls).
pthread_mutex_t g_method_table_mu = PTHREAD_MUTEX_INITIALIZER;
MethodSlot g_method_table[kMethodTableCap] = {};

// Per-step coverage delta buffers (never hold across JVMTI/JNI calls).
pthread_mutex_t g_cov_mu = PTHREAD_MUTEX_INITIALIZER;
uint32_t g_cov_edges[kMaxCovDelta] = {};
uint32_t g_cov_blocks[kMaxCovDelta] = {};
size_t g_cov_edge_count = 0;
size_t g_cov_block_count = 0;

__thread bool t_in_arm_cb = false;
__thread bool t_in_bp_cb = false;

void copy_cstr(char* dst, size_t dst_size, const char* src, size_t src_len) {
    if (dst_size == 0) return;
    size_t n = src_len < (dst_size - 1) ? src_len : (dst_size - 1);
    if (n > 0) memcpy(dst, src, n);
    dst[n] = '\0';
}

bool ends_with(const char* s, size_t len, const char* suffix) {
    size_t slen = strlen(suffix);
    return len > slen && memcmp(s + (len - slen), suffix, slen) == 0;
}

// Convert applicationId (e.g. "com.google.samples.apps.nowinandroid.demo.debug")
// into a JNI signature prefix ("Lcom/google/samples/apps/nowinandroid/") by
// stripping common Android buildType/flavor applicationId suffixes.
void build_pkg_sig_prefix(const char* pkg) {
    g_pkg_sig_prefix[0] = '\0';
    g_pkg_sig_prefix_len = 0;
    if (pkg == nullptr || pkg[0] == '\0') return;

    char base[kMaxPkgBytes];
    copy_cstr(base, sizeof(base), pkg, strlen(pkg));
    size_t len = strlen(base);

    static const char* const kSuffixes[] = {
        ".debug", ".release", ".benchmark", ".demo",
        ".prod",  ".staging", ".dev",       ".qa",
    };
    bool stripped = true;
    while (stripped) {
        stripped = false;
        for (const char* suf : kSuffixes) {
            if (ends_with(base, len, suf)) {
                // Keep at least two dot-separated segments (e.g. "a.b").
                size_t new_len = len - strlen(suf);
                if (memchr(base, '.', new_len) != nullptr) {
                    len = new_len;
                    base[len] = '\0';
                    stripped = true;
                    break;
                }
            }
        }
    }

    size_t pos = 0;
    if (pos + 1 < sizeof(g_pkg_sig_prefix)) g_pkg_sig_prefix[pos++] = 'L';
    for (size_t i = 0; i < len && pos + 2 < sizeof(g_pkg_sig_prefix); ++i) {
        g_pkg_sig_prefix[pos++] = (base[i] == '.') ? '/' : base[i];
    }
    if (pos + 1 < sizeof(g_pkg_sig_prefix)) g_pkg_sig_prefix[pos++] = '/';
    g_pkg_sig_prefix[pos] = '\0';
    g_pkg_sig_prefix_len = pos;
}

// Options format:
//   "<dexPath>"
//   "<dexPath>|<pkg>"
//   "<dexPath>|<pkg>|cov"   (opt-in one-shot JVMTI breakpoint coverage)
void parse_options(const char* options) {
    g_dex_path[0] = '\0';
    g_pkg_name[0] = '\0';
    g_pkg_sig_prefix[0] = '\0';
    g_pkg_sig_prefix_len = 0;
    g_coverage_enabled = false;
    if (options == nullptr || options[0] == '\0') return;

    const char* sep1 = strchr(options, '|');
    if (sep1 == nullptr) {
        copy_cstr(g_dex_path, sizeof(g_dex_path), options, strlen(options));
        return;
    }

    copy_cstr(g_dex_path, sizeof(g_dex_path), options,
              static_cast<size_t>(sep1 - options));

    const char* pkg_start = sep1 + 1;
    const char* sep2 = strchr(pkg_start, '|');
    if (sep2 == nullptr) {
        copy_cstr(g_pkg_name, sizeof(g_pkg_name), pkg_start, strlen(pkg_start));
    } else {
        copy_cstr(g_pkg_name, sizeof(g_pkg_name), pkg_start,
                  static_cast<size_t>(sep2 - pkg_start));
        const char* flags = sep2 + 1;
        if (strcmp(flags, "cov") == 0) {
            g_coverage_enabled = true;
        }
    }
    if (g_coverage_enabled) {
        build_pkg_sig_prefix(g_pkg_name);
    }
}

inline uint32_t fnv1a_update(uint32_t h, const char* s) {
    if (s == nullptr) return h;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(s);
         *p != '\0'; ++p) {
        h ^= static_cast<uint32_t>(*p);
        h *= 16777619U;
    }
    return h;
}

inline uint32_t fnv1a_update_byte(uint32_t h, unsigned char c) {
    h ^= static_cast<uint32_t>(c);
    h *= 16777619U;
    return h;
}

uint32_t compute_block_id(const char* cls_sig, const char* method_name,
                          const char* method_sig, jlocation loc) {
    uint32_t h = 2166136261U;
    h = fnv1a_update(h, cls_sig);
    h = fnv1a_update_byte(h, '#');
    h = fnv1a_update(h, method_name);
    h = fnv1a_update_byte(h, '#');
    h = fnv1a_update(h, method_sig);
    h = fnv1a_update_byte(h, '@');
    char loc_buf[32];
    snprintf(loc_buf, sizeof(loc_buf), "%lld", static_cast<long long>(loc));
    h = fnv1a_update(h, loc_buf);
    uint32_t id = h & 0x7fffffffU;
    return id == 0 ? 1U : id;
}

inline size_t hash_ptr(uintptr_t ptr) {
    uint64_t x = static_cast<uint64_t>(ptr);
    x ^= x >> 33;
    x *= 0xff51afd7ed558ccdULL;
    x ^= x >> 33;
    return static_cast<size_t>(x) & (kMethodTableCap - 1);
}

// Inserts (method -> block_id) if not already tracked. Returns true if newly
// inserted (caller should arm breakpoint), false if already present or full.
bool method_table_insert_if_absent(jmethodID method, uint32_t block_id) {
    uintptr_t key = reinterpret_cast<uintptr_t>(method);
    if (key == 0) return false;
    size_t idx = hash_ptr(key);

    pthread_mutex_lock(&g_method_table_mu);
    for (size_t probe = 0; probe < kMethodTableCap; ++probe) {
        size_t slot = (idx + probe) & (kMethodTableCap - 1);
        uintptr_t cur = g_method_table[slot].key;
        if (cur == key) {
            pthread_mutex_unlock(&g_method_table_mu);
            return false;
        }
        if (cur == 0) {
            g_method_table[slot] = {key, block_id, 0};
            pthread_mutex_unlock(&g_method_table_mu);
            return true;
        }
    }
    pthread_mutex_unlock(&g_method_table_mu);
    return false;
}

// Atomically marks method as fired on first hit and outputs its block_id.
// Returns true on first hit, false if unknown or already fired.
bool method_table_mark_fired(jmethodID method, uint32_t* out_block_id) {
    uintptr_t key = reinterpret_cast<uintptr_t>(method);
    if (key == 0) return false;
    size_t idx = hash_ptr(key);

    pthread_mutex_lock(&g_method_table_mu);
    for (size_t probe = 0; probe < kMethodTableCap; ++probe) {
        size_t slot = (idx + probe) & (kMethodTableCap - 1);
        uintptr_t cur = g_method_table[slot].key;
        if (cur == 0) {
            pthread_mutex_unlock(&g_method_table_mu);
            return false;
        }
        if (cur == key) {
            if (g_method_table[slot].fired != 0) {
                pthread_mutex_unlock(&g_method_table_mu);
                return false;
            }
            g_method_table[slot].fired = 1;
            *out_block_id = g_method_table[slot].block_id;
            pthread_mutex_unlock(&g_method_table_mu);
            return true;
        }
    }
    pthread_mutex_unlock(&g_method_table_mu);
    return false;
}

void arm_class(jvmtiEnv* jvmti, jclass klass) {
    if (!g_coverage_ready || t_in_arm_cb || jvmti == nullptr ||
        klass == nullptr || g_pkg_sig_prefix_len == 0) {
        return;
    }
    if (__atomic_load_n(&g_armed_count, __ATOMIC_RELAXED) >= kMaxArmedMethods) {
        return;
    }
    t_in_arm_cb = true;

    char* cls_sig = nullptr;
    jmethodID* methods = nullptr;
    do {
        if (jvmti->GetClassSignature(klass, &cls_sig, nullptr) !=
                JVMTI_ERROR_NONE ||
            cls_sig == nullptr) {
            break;
        }
        if (strncmp(cls_sig, g_pkg_sig_prefix, g_pkg_sig_prefix_len) != 0) {
            break;
        }

        jint cls_mods = 0;
        if (jvmti->GetClassModifiers(klass, &cls_mods) == JVMTI_ERROR_NONE &&
            (cls_mods & kAccInterface) != 0) {
            break;
        }

        jint method_count = 0;
        if (jvmti->GetClassMethods(klass, &method_count, &methods) !=
                JVMTI_ERROR_NONE ||
            methods == nullptr || method_count <= 0) {
            break;
        }

        for (jint i = 0; i < method_count; ++i) {
            if (__atomic_load_n(&g_armed_count, __ATOMIC_RELAXED) >=
                kMaxArmedMethods) {
                break;
            }
            jmethodID m = methods[i];
            if (m == nullptr) continue;

            jint mods = 0;
            if (jvmti->GetMethodModifiers(m, &mods) != JVMTI_ERROR_NONE) {
                continue;
            }
            if ((mods & (kAccNative | kAccAbstract)) != 0) {
                continue;
            }

            jlocation start_loc = -1;
            jlocation end_loc = -1;
            if (jvmti->GetMethodLocation(m, &start_loc, &end_loc) !=
                    JVMTI_ERROR_NONE ||
                start_loc < 0 || end_loc < start_loc) {
                continue;
            }

            char* mname = nullptr;
            char* msig = nullptr;
            jvmti->GetMethodName(m, &mname, &msig, nullptr);
            uint32_t block_id = compute_block_id(cls_sig, mname, msig, start_loc);
            if (mname != nullptr) {
                jvmti->Deallocate(reinterpret_cast<unsigned char*>(mname));
            }
            if (msig != nullptr) {
                jvmti->Deallocate(reinterpret_cast<unsigned char*>(msig));
            }

            if (!method_table_insert_if_absent(m, block_id)) {
                continue;
            }

            jvmtiError bp_err = jvmti->SetBreakpoint(m, start_loc);
            if (bp_err == JVMTI_ERROR_NONE) {
                __atomic_fetch_add(&g_armed_count, 1, __ATOMIC_RELAXED);
            }
        }
    } while (false);

    if (methods != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(methods));
    }
    if (cls_sig != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(cls_sig));
    }
    t_in_arm_cb = false;
}

void arm_loaded_classes(jvmtiEnv* jvmti, JNIEnv* env) {
    if (!g_coverage_ready || jvmti == nullptr || env == nullptr ||
        g_pkg_sig_prefix_len == 0) {
        return;
    }
    jint count = 0;
    jclass* classes = nullptr;
    if (jvmti->GetLoadedClasses(&count, &classes) != JVMTI_ERROR_NONE ||
        classes == nullptr) {
        return;
    }
    for (jint i = 0; i < count; ++i) {
        if (__atomic_load_n(&g_armed_count, __ATOMIC_RELAXED) <
            kMaxArmedMethods) {
            arm_class(jvmti, classes[i]);
        }
        env->DeleteLocalRef(classes[i]);
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char*>(classes));
}

void JNICALL on_jvmti_class_prepare(jvmtiEnv* jvmti, JNIEnv* /*env*/,
                                    jthread /*thread*/, jclass klass) {
    arm_class(jvmti, klass);
}

void JNICALL on_jvmti_breakpoint(jvmtiEnv* jvmti, JNIEnv* /*env*/,
                                 jthread /*thread*/, jmethodID method,
                                 jlocation location) {
    if (t_in_bp_cb || jvmti == nullptr || method == nullptr) return;
    t_in_bp_cb = true;

    // One-shot: clear immediately outside any lock so every method pays at most
    // one trap in the entire process lifetime (~0% steady-state overhead).
    jvmti->ClearBreakpoint(method, location);

    uint32_t block_id = 0;
    if (method_table_mark_fired(method, &block_id)) {
        // Emit the deterministic 31-bit FNV-1a method-entry ID directly into
        // both edges and blocks (single-node unique ID, independent of
        // first-hit discovery order).
        pthread_mutex_lock(&g_cov_mu);
        if (g_cov_edge_count < kMaxCovDelta) {
            g_cov_edges[g_cov_edge_count++] = block_id;
        }
        if (g_cov_block_count < kMaxCovDelta) {
            g_cov_blocks[g_cov_block_count++] = block_id;
        }
        pthread_mutex_unlock(&g_cov_mu);
    }

    t_in_bp_cb = false;
}

// Packed format: IntArray(1 + edges.size + blocks.size) where [0] = edges.size,
// [1..edges.size] = edges, remaining = blocks; returns IntArray(0) when empty.
jintArray JNICALL native_drain_coverage(JNIEnv* env, jclass /*clazz*/) {
    jint edges_snap[kMaxCovDelta];
    jint blocks_snap[kMaxCovDelta];
    size_t edge_count = 0;
    size_t block_count = 0;

    pthread_mutex_lock(&g_cov_mu);
    edge_count = g_cov_edge_count;
    block_count = g_cov_block_count;
    if (edge_count > 0) {
        memcpy(edges_snap, g_cov_edges, edge_count * sizeof(jint));
        g_cov_edge_count = 0;
    }
    if (block_count > 0) {
        memcpy(blocks_snap, g_cov_blocks, block_count * sizeof(jint));
        g_cov_block_count = 0;
    }
    pthread_mutex_unlock(&g_cov_mu);

    if (edge_count == 0 && block_count == 0) {
        return env->NewIntArray(0);
    }

    jsize total = static_cast<jsize>(1 + edge_count + block_count);
    jintArray out = env->NewIntArray(total);
    if (out == nullptr) return nullptr;

    jint header = static_cast<jint>(edge_count);
    env->SetIntArrayRegion(out, 0, 1, &header);
    if (edge_count > 0) {
        env->SetIntArrayRegion(out, 1, static_cast<jsize>(edge_count),
                               edges_snap);
    }
    if (block_count > 0) {
        env->SetIntArrayRegion(out, static_cast<jsize>(1 + edge_count),
                               static_cast<jsize>(block_count), blocks_snap);
    }
    return out;
}

jint JNICALL native_armed_method_count(JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(__atomic_load_n(&g_armed_count, __ATOMIC_RELAXED));
}

bool check_and_clear_exception(JNIEnv* env, const char* step) {
    if (!env->ExceptionCheck()) return false;
    __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                        "Java exception during %s", step);
    env->ExceptionDescribe();
    env->ExceptionClear();
    return true;
}

void* bootstrap_thread(void* /*arg*/) {
    if (g_vm == nullptr) return nullptr;
    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "AttachCurrentThread failed");
        return nullptr;
    }

    do {
        // Arm already-loaded app classes only when opt-in `|cov` coverage is enabled.
        if (g_coverage_ready) {
            arm_loaded_classes(g_jvmti, env);
        }

        if (g_dex_path[0] == '\0') {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "no helper dex path provided in agent options");
            break;
        }

        jclass cl_cls = env->FindClass("java/lang/ClassLoader");
        if (check_and_clear_exception(env, "FindClass ClassLoader") ||
            cl_cls == nullptr) {
            break;
        }
        jmethodID get_sys_cl = env->GetStaticMethodID(
            cl_cls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
        if (check_and_clear_exception(env, "getSystemClassLoader mid") ||
            get_sys_cl == nullptr) {
            env->DeleteLocalRef(cl_cls);
            break;
        }
        jobject sys_cl = env->CallStaticObjectMethod(cl_cls, get_sys_cl);
        env->DeleteLocalRef(cl_cls);
        if (check_and_clear_exception(env, "getSystemClassLoader") ||
            sys_cl == nullptr) {
            break;
        }

        jclass dcl_cls = env->FindClass("dalvik/system/DexClassLoader");
        if (check_and_clear_exception(env, "FindClass DexClassLoader") ||
            dcl_cls == nullptr) {
            env->DeleteLocalRef(sys_cl);
            break;
        }
        jmethodID dcl_ctor = env->GetMethodID(
            dcl_cls, "<init>",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
            "Ljava/lang/ClassLoader;)V");
        if (check_and_clear_exception(env, "DexClassLoader.<init> mid") ||
            dcl_ctor == nullptr) {
            env->DeleteLocalRef(dcl_cls);
            env->DeleteLocalRef(sys_cl);
            break;
        }

        jstring j_dex_path = env->NewStringUTF(g_dex_path);
        jobject dcl =
            env->NewObject(dcl_cls, dcl_ctor, j_dex_path, nullptr, nullptr, sys_cl);
        env->DeleteLocalRef(sys_cl);
        if (check_and_clear_exception(env, "new DexClassLoader") ||
            dcl == nullptr) {
            env->DeleteLocalRef(dcl_cls);
            env->DeleteLocalRef(j_dex_path);
            break;
        }

        g_helper_classloader = env->NewGlobalRef(dcl);

        jmethodID load_class = env->GetMethodID(
            dcl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
        env->DeleteLocalRef(dcl_cls);
        if (check_and_clear_exception(env, "loadClass mid") ||
            load_class == nullptr) {
            env->DeleteLocalRef(dcl);
            env->DeleteLocalRef(j_dex_path);
            break;
        }

        jstring j_cls_name =
            env->NewStringUTF("me.uzaaft.bombadil.jvmti.JvmtiHelper");
        jclass helper_cls = static_cast<jclass>(
            env->CallObjectMethod(dcl, load_class, j_cls_name));
        env->DeleteLocalRef(j_cls_name);
        env->DeleteLocalRef(dcl);
        if (check_and_clear_exception(env, "loadClass JvmtiHelper") ||
            helper_cls == nullptr) {
            env->DeleteLocalRef(j_dex_path);
            break;
        }

        static const JNINativeMethod kNativeMethods[] = {
            {"nativeDrainCoverage", "()[I",
             reinterpret_cast<void*>(&native_drain_coverage)},
            {"nativeArmedMethodCount", "()I",
             reinterpret_cast<void*>(&native_armed_method_count)},
        };
        constexpr jint kNativeMethodCount = static_cast<jint>(
            sizeof(kNativeMethods) / sizeof(kNativeMethods[0]));
        if (env->RegisterNatives(helper_cls, kNativeMethods,
                                 kNativeMethodCount) != JNI_OK ||
            check_and_clear_exception(env, "RegisterNatives")) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "RegisterNatives failed on JvmtiHelper");
            env->DeleteLocalRef(helper_cls);
            env->DeleteLocalRef(j_dex_path);
            break;
        }

        jmethodID start_mid = env->GetStaticMethodID(
            helper_cls, "start", "(Ljava/lang/String;Ljava/lang/String;)V");
        if (check_and_clear_exception(env, "JvmtiHelper.start mid") ||
            start_mid == nullptr) {
            env->DeleteLocalRef(helper_cls);
            env->DeleteLocalRef(j_dex_path);
            break;
        }

        jstring j_pkg = env->NewStringUTF(g_pkg_name);
        env->CallStaticVoidMethod(helper_cls, start_mid, j_dex_path, j_pkg);
        check_and_clear_exception(env, "JvmtiHelper.start");

        env->DeleteLocalRef(j_pkg);
        env->DeleteLocalRef(j_dex_path);
        env->DeleteLocalRef(helper_cls);

        __android_log_print(
            ANDROID_LOG_INFO, kLogTag,
            "bootstrapped JvmtiHelper (dex=%s pkg=%s prefix=%s cov=%d armed=%u)",
            g_dex_path, g_pkg_name, g_pkg_sig_prefix,
            g_coverage_ready ? 1 : 0,
            __atomic_load_n(&g_armed_count, __ATOMIC_RELAXED));
    } while (false);

    g_vm->DetachCurrentThread();
    return nullptr;
}

jint attach_agent(JavaVM* vm, char* options) {
    if (vm == nullptr) return JNI_ERR;
    if (__atomic_exchange_n(&g_bootstrapped, 1, __ATOMIC_ACQ_REL) != 0) {
        return JNI_OK;
    }

    g_vm = vm;
    parse_options(options);

    jvmtiEnv* jvmti = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) !=
            JNI_OK ||
        jvmti == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "GetEnv(JVMTI_VERSION_1_2) failed");
        return JNI_ERR;
    }
    g_jvmti = jvmti;

    // Never request can_generate_exception_events (uncaught exceptions are
    // captured in JvmtiHelper via Thread.setDefaultUncaughtExceptionHandler).
    // Request breakpoint/class-prepare capabilities strictly when `|cov` is
    // explicitly opted into.
    if (g_coverage_enabled && g_pkg_sig_prefix_len > 0) {
        jvmtiCapabilities bp_caps;
        memset(&bp_caps, 0, sizeof(bp_caps));
        bp_caps.can_generate_breakpoint_events = 1;
        jvmtiError bp_err = jvmti->AddCapabilities(&bp_caps);
        if (bp_err != JVMTI_ERROR_NONE) {
            __android_log_print(
                ANDROID_LOG_WARN, kLogTag,
                "AddCapabilities(breakpoint_events) failed: %d (continuing without coverage)",
                bp_err);
        } else {
            jvmtiEventCallbacks callbacks;
            memset(&callbacks, 0, sizeof(callbacks));
            callbacks.ClassPrepare = &on_jvmti_class_prepare;
            callbacks.Breakpoint = &on_jvmti_breakpoint;
            if (jvmti->SetEventCallbacks(&callbacks, sizeof(callbacks)) ==
                JVMTI_ERROR_NONE) {
                g_coverage_ready = true;
                jvmti->SetEventNotificationMode(
                    JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr);
                jvmti->SetEventNotificationMode(
                    JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, nullptr);
            }
        }
    }

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t tid;
    int rc = pthread_create(&tid, &attr, &bootstrap_thread, nullptr);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "pthread_create(bootstrap_thread) failed: %d", rc);
        return JNI_ERR;
    }

    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "Agent_OnAttach succeeded (options=%s cov=%d)",
                        options ? options : "", g_coverage_ready ? 1 : 0);
    return JNI_OK;
}

}  // namespace

extern "C" {

BOMBADIL_JVMTI_EXPORT JNIEXPORT jint JNICALL Agent_OnAttach(
    JavaVM* vm, char* options, void* /*reserved*/) {
    return attach_agent(vm, options);
}

BOMBADIL_JVMTI_EXPORT JNIEXPORT jint JNICALL Agent_OnLoad(
    JavaVM* vm, char* options, void* /*reserved*/) {
    return attach_agent(vm, options);
}

}  // extern "C"
