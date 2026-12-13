#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <string.h>

#define BOMBADIL_JVMTI_EXPORT __attribute__((visibility("default")))

namespace {

constexpr const char* kLogTag = "BombadilJvmti";
JavaVM* g_vm = nullptr;
jobject g_helper_classloader = nullptr;
char g_dex_path[512] = {};
char g_pkg_name[256] = {};
int g_bootstrapped = 0;

void copy_cstr(char* dst, size_t dst_size, const char* src, size_t len) {
    size_t n = len < dst_size - 1 ? len : dst_size - 1;
    if (n > 0) memcpy(dst, src, n);
    dst[n] = '\0';
}

bool clear_exc(JNIEnv* env, const char* step) {
    if (!env->ExceptionCheck()) return false;
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Java exception during %s", step);
    env->ExceptionDescribe();
    env->ExceptionClear();
    return true;
}

void* bootstrap_thread(void*) {
    JNIEnv* env = nullptr;
    if (g_vm == nullptr || g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
        return nullptr;
    }
    if (g_dex_path[0] != '\0') {
        if (env->PushLocalFrame(16) < 0) {
            clear_exc(env, "PushLocalFrame");
        } else {
            jclass cl_cls = env->FindClass("java/lang/ClassLoader");
            jmethodID get_sys = cl_cls ? env->GetStaticMethodID(cl_cls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
            jobject sys_cl = get_sys ? env->CallStaticObjectMethod(cl_cls, get_sys) : nullptr;
            jclass dcl_cls = (!clear_exc(env, "getSystemClassLoader") && sys_cl) ? env->FindClass("dalvik/system/DexClassLoader") : nullptr;
            jmethodID dcl_ctor = dcl_cls ? env->GetMethodID(dcl_cls, "<init>", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/ClassLoader;)V") : nullptr;
            jstring j_dex = dcl_ctor ? env->NewStringUTF(g_dex_path) : nullptr;
            jobject dcl = j_dex ? env->NewObject(dcl_cls, dcl_ctor, j_dex, nullptr, nullptr, sys_cl) : nullptr;
            if (!clear_exc(env, "new DexClassLoader") && dcl) {
                g_helper_classloader = env->NewGlobalRef(dcl);
                jmethodID load_cls = env->GetMethodID(dcl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
                jstring j_name = load_cls ? env->NewStringUTF("me.uzaaft.bombadil.jvmti.JvmtiHelper") : nullptr;
                auto helper_cls = j_name ? static_cast<jclass>(env->CallObjectMethod(dcl, load_cls, j_name)) : nullptr;
                if (!clear_exc(env, "loadClass JvmtiHelper") && helper_cls) {
                    jmethodID start_mid = env->GetStaticMethodID(helper_cls, "start", "(Ljava/lang/String;Ljava/lang/String;)V");
                    if (!clear_exc(env, "JvmtiHelper.start mid") && start_mid) {
                        jstring j_pkg = env->NewStringUTF(g_pkg_name);
                        if (!clear_exc(env, "NewStringUTF pkg") && j_pkg) {
                            env->CallStaticVoidMethod(helper_cls, start_mid, j_dex, j_pkg);
                            if (!clear_exc(env, "JvmtiHelper.start")) {
                                __android_log_print(ANDROID_LOG_INFO, kLogTag, "bootstrapped JvmtiHelper (dex=%s pkg=%s)", g_dex_path, g_pkg_name);
                            }
                        }
                    }
                }
            }
            env->PopLocalFrame(nullptr);
        }
    }
    g_vm->DetachCurrentThread();
    return nullptr;
}

jint attach_agent(JavaVM* vm, char* options) {
    if (vm == nullptr) return JNI_ERR;
    if (__atomic_exchange_n(&g_bootstrapped, 1, __ATOMIC_ACQ_REL) != 0) return JNI_OK;
    g_vm = vm;
    if (options && options[0]) {
        const char* sep = strchr(options, '|');
        if (!sep) {
            copy_cstr(g_dex_path, sizeof(g_dex_path), options, strlen(options));
        } else {
            copy_cstr(g_dex_path, sizeof(g_dex_path), options, static_cast<size_t>(sep - options));
            const char* pkg = sep + 1;
            const char* sep2 = strchr(pkg, '|');
            copy_cstr(g_pkg_name, sizeof(g_pkg_name), pkg, sep2 ? static_cast<size_t>(sep2 - pkg) : strlen(pkg));
        }
    }
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t tid;
    int rc = pthread_create(&tid, &attr, &bootstrap_thread, nullptr);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "pthread_create failed: %d", rc);
        return JNI_ERR;
    }
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "Agent_OnAttach succeeded (options=%s)", options ? options : "");
    return JNI_OK;
}

}  // namespace

extern "C" {
BOMBADIL_JVMTI_EXPORT JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void*) {
    return attach_agent(vm, options);
}
BOMBADIL_JVMTI_EXPORT JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void*) {
    return attach_agent(vm, options);
}
}
