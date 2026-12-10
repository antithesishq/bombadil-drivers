#pragma once

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

namespace bombadil {

// Header-only IPC server embedded directly into each standalone GPU debug layer
// (.so) so there are zero cross-.so DT_NEEDED dependencies and zero libc++ deps.
//
// Listens on an abstract AF_UNIX socket:
//   - GLES layer:   \0bombadil-gles-<pid>
//   - Vulkan layer: \0bombadil-vk-<pid>
//
// Wire protocol (JSONL, one '\n'-terminated line per event):
//   On client connect:
//     {"type":"hello","pid":<pid>,"renderer":"gles"|"vulkan","seq":<seq>,"tsNs":<ts>}\n
//   On every frame swap/present:
//     {"type":"frame","renderer":"gles"|"vulkan","seq":<seq>,"tsNs":<ts>}\n
struct GpuIpcServer {
    const char* socket_tag;     // "gles" or "vk"
    const char* renderer_name;  // "gles" or "vulkan"
    pthread_mutex_t mu;
    int started;
    int client_fd;
    uint64_t frame_seq;
    uint64_t last_ts_ns;

    static uint64_t monotonic_now_ns() {
        struct timespec ts;
        if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
            return 0;
        }
        return static_cast<uint64_t>(ts.tv_sec) * 1000000000ULL +
               static_cast<uint64_t>(ts.tv_nsec);
    }

    static bool send_nonblocking(int fd, const char* data, size_t len) {
        ssize_t n = send(fd, data, len, MSG_NOSIGNAL | MSG_DONTWAIT);
        return n == static_cast<ssize_t>(len);
    }

    static bool configure_client_fd(int fd) {
        int fd_flags = fcntl(fd, F_GETFD, 0);
        if (fd_flags >= 0) {
            fcntl(fd, F_SETFD, fd_flags | FD_CLOEXEC);
        }
        int fl = fcntl(fd, F_GETFL, 0);
        if (fl < 0 || fcntl(fd, F_SETFL, fl | O_NONBLOCK) < 0) {
            return false;
        }
        return true;
    }

    static bool verify_peer_credentials(int fd) {
        struct ucred cred;
        socklen_t cred_len = sizeof(cred);
        if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &cred_len) != 0 ||
            cred_len != sizeof(cred)) {
            return false;
        }
        uid_t self_uid = getuid();
        return cred.uid == 2000 || cred.uid == 0 || cred.uid == self_uid;
    }

    static void* thread_entry(void* arg) {
        static_cast<GpuIpcServer*>(arg)->run_server();
        return nullptr;
    }

    void ensure_started() {
        if (__atomic_load_n(&started, __ATOMIC_ACQUIRE) != 0) {
            return;
        }
        if (__atomic_exchange_n(&started, 1, __ATOMIC_ACQ_REL) != 0) {
            return;
        }
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_t tid;
        int rc = pthread_create(&tid, &attr, &GpuIpcServer::thread_entry, this);
        pthread_attr_destroy(&attr);
        if (rc != 0) {
            __android_log_print(ANDROID_LOG_WARN, "BombadilGpuLayer",
                                "pthread_create failed for %s layer: %d",
                                renderer_name, rc);
            __atomic_store_n(&started, 0, __ATOMIC_RELEASE);
        }
    }

    void notify_frame() {
        ensure_started();
        uint64_t ts_ns = monotonic_now_ns();

        pthread_mutex_lock(&mu);
        uint64_t seq = ++frame_seq;
        last_ts_ns = ts_ns;
        int fd = client_fd;
        if (fd >= 0) {
            char buf[160];
            int n = snprintf(
                buf, sizeof(buf),
                "{\"type\":\"frame\",\"renderer\":\"%s\",\"seq\":%" PRIu64
                ",\"tsNs\":%" PRIu64 "}\n",
                renderer_name, seq, ts_ns);
            if (n <= 0 || static_cast<size_t>(n) >= sizeof(buf) ||
                !send_nonblocking(fd, buf, static_cast<size_t>(n))) {
                close(fd);
                client_fd = -1;
            }
        }
        pthread_mutex_unlock(&mu);
    }

    void run_server() {
        pid_t pid = getpid();
        int listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (listen_fd < 0) {
            __android_log_print(ANDROID_LOG_WARN, "BombadilGpuLayer",
                                "socket(AF_UNIX) failed for %s: errno=%d",
                                renderer_name, errno);
            return;
        }

        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        addr.sun_path[0] = '\0';
        int name_len = snprintf(addr.sun_path + 1, sizeof(addr.sun_path) - 1,
                                "bombadil-%s-%d", socket_tag, static_cast<int>(pid));
        if (name_len <= 0 ||
            static_cast<size_t>(name_len) >= sizeof(addr.sun_path) - 1) {
            close(listen_fd);
            return;
        }
        socklen_t addr_len = static_cast<socklen_t>(
            offsetof(struct sockaddr_un, sun_path) + 1 + name_len);

        if (bind(listen_fd, reinterpret_cast<struct sockaddr*>(&addr), addr_len) != 0) {
            __android_log_print(ANDROID_LOG_WARN, "BombadilGpuLayer",
                                "bind(@bombadil-%s-%d) failed: errno=%d",
                                socket_tag, static_cast<int>(pid), errno);
            close(listen_fd);
            return;
        }

        if (listen(listen_fd, 4) != 0) {
            __android_log_print(ANDROID_LOG_WARN, "BombadilGpuLayer",
                                "listen(@bombadil-%s-%d) failed: errno=%d",
                                socket_tag, static_cast<int>(pid), errno);
            close(listen_fd);
            return;
        }

        __android_log_print(ANDROID_LOG_INFO, "BombadilGpuLayer",
                            "listening on @bombadil-%s-%d (%s)",
                            socket_tag, static_cast<int>(pid), renderer_name);

        for (;;) {
            int cfd = accept(listen_fd, nullptr, nullptr);
            if (cfd < 0) {
                if (errno == EINTR || errno == EAGAIN || errno == ECONNABORTED) {
                    continue;
                }
                __android_log_print(ANDROID_LOG_WARN, "BombadilGpuLayer",
                                    "accept(@bombadil-%s-%d) failed: errno=%d",
                                    socket_tag, static_cast<int>(pid), errno);
                break;
            }

            if (!verify_peer_credentials(cfd) || !configure_client_fd(cfd)) {
                close(cfd);
                continue;
            }

            pthread_mutex_lock(&mu);
            if (client_fd >= 0) {
                close(client_fd);
                client_fd = -1;
            }
            char hello[192];
            int n = snprintf(
                hello, sizeof(hello),
                "{\"type\":\"hello\",\"pid\":%d,\"renderer\":\"%s\",\"seq\":%" PRIu64
                ",\"tsNs\":%" PRIu64 "}\n",
                static_cast<int>(pid), renderer_name, frame_seq, last_ts_ns);
            if (n > 0 && static_cast<size_t>(n) < sizeof(hello) &&
                send_nonblocking(cfd, hello, static_cast<size_t>(n))) {
                client_fd = cfd;
            } else {
                close(cfd);
            }
            pthread_mutex_unlock(&mu);
        }

        close(listen_fd);
    }
};

}  // namespace bombadil
