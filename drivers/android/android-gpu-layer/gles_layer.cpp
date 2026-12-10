#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <string.h>

#include "bombadil_gpu_ipc.h"

namespace {

typedef void (*PFNEGLVOIDFUNCTIONPROC)(void);
typedef void* (*PFNEGLGETNEXTLAYERPROCADDRESSPROC)(void*, const char*);

typedef EGLBoolean(EGLAPIENTRYP PFN_eglSwapBuffers)(EGLDisplay dpy,
                                                    EGLSurface surface);
typedef EGLBoolean(EGLAPIENTRYP PFN_eglSwapBuffersWithDamage)(
    EGLDisplay dpy, EGLSurface surface, const EGLint* rects, EGLint n_rects);

bombadil::GpuIpcServer g_ipc = {
    "gles",
    "gles",
    PTHREAD_MUTEX_INITIALIZER,
    0,
    -1,
    0,
    0,
};

PFN_eglSwapBuffers g_next_eglSwapBuffers = nullptr;
PFN_eglSwapBuffersWithDamage g_next_eglSwapBuffersWithDamageKHR = nullptr;
PFN_eglSwapBuffersWithDamage g_next_eglSwapBuffersWithDamageEXT = nullptr;

EGLBoolean EGLAPIENTRY hook_eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {
    PFN_eglSwapBuffers next =
        __atomic_load_n(&g_next_eglSwapBuffers, __ATOMIC_ACQUIRE);
    if (next == nullptr) {
        return EGL_FALSE;
    }
    EGLBoolean ok = next(dpy, surface);
    if (ok == EGL_TRUE) {
        g_ipc.notify_frame();
    }
    return ok;
}

EGLBoolean EGLAPIENTRY hook_eglSwapBuffersWithDamageKHR(EGLDisplay dpy,
                                                        EGLSurface surface,
                                                        const EGLint* rects,
                                                        EGLint n_rects) {
    PFN_eglSwapBuffersWithDamage next =
        __atomic_load_n(&g_next_eglSwapBuffersWithDamageKHR, __ATOMIC_ACQUIRE);
    if (next == nullptr) {
        return EGL_FALSE;
    }
    EGLBoolean ok = next(dpy, surface, rects, n_rects);
    if (ok == EGL_TRUE) {
        g_ipc.notify_frame();
    }
    return ok;
}

EGLBoolean EGLAPIENTRY hook_eglSwapBuffersWithDamageEXT(EGLDisplay dpy,
                                                        EGLSurface surface,
                                                        const EGLint* rects,
                                                        EGLint n_rects) {
    PFN_eglSwapBuffersWithDamage next =
        __atomic_load_n(&g_next_eglSwapBuffersWithDamageEXT, __ATOMIC_ACQUIRE);
    if (next == nullptr) {
        return EGL_FALSE;
    }
    EGLBoolean ok = next(dpy, surface, rects, n_rects);
    if (ok == EGL_TRUE) {
        g_ipc.notify_frame();
    }
    return ok;
}

}  // namespace

extern "C" {

__attribute__((visibility("default"))) void AndroidGLESLayer_Initialize(
    void* /*layer_id*/,
    PFNEGLGETNEXTLAYERPROCADDRESSPROC /*get_next_layer_proc_address*/) {
    g_ipc.ensure_started();
}

__attribute__((visibility("default"))) PFNEGLVOIDFUNCTIONPROC
AndroidGLESLayer_GetProcAddress(const char* funcName,
                                PFNEGLVOIDFUNCTIONPROC next) {
    if (funcName == nullptr || next == nullptr) {
        return next;
    }

    if (strcmp(funcName, "eglSwapBuffers") == 0) {
        auto fn = reinterpret_cast<PFN_eglSwapBuffers>(next);
        if (fn != &hook_eglSwapBuffers) {
            __atomic_store_n(&g_next_eglSwapBuffers, fn, __ATOMIC_RELEASE);
        }
        return reinterpret_cast<PFNEGLVOIDFUNCTIONPROC>(&hook_eglSwapBuffers);
    }

    if (strcmp(funcName, "eglSwapBuffersWithDamageKHR") == 0) {
        auto fn = reinterpret_cast<PFN_eglSwapBuffersWithDamage>(next);
        if (fn != &hook_eglSwapBuffersWithDamageKHR) {
            __atomic_store_n(&g_next_eglSwapBuffersWithDamageKHR, fn,
                             __ATOMIC_RELEASE);
        }
        return reinterpret_cast<PFNEGLVOIDFUNCTIONPROC>(
            &hook_eglSwapBuffersWithDamageKHR);
    }

    if (strcmp(funcName, "eglSwapBuffersWithDamageEXT") == 0) {
        auto fn = reinterpret_cast<PFN_eglSwapBuffersWithDamage>(next);
        if (fn != &hook_eglSwapBuffersWithDamageEXT) {
            __atomic_store_n(&g_next_eglSwapBuffersWithDamageEXT, fn,
                             __ATOMIC_RELEASE);
        }
        return reinterpret_cast<PFNEGLVOIDFUNCTIONPROC>(
            &hook_eglSwapBuffersWithDamageEXT);
    }

    return next;
}

}  // extern "C"
