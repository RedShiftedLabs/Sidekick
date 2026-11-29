#include "net.h"

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/types.h>
#define SOCKET_ERROR -1
typedef struct sockaddr_in SOCKADDR_IN;
typedef struct sockaddr SOCKADDR;
typedef struct in_addr IN_ADDR;

#include "util/log.h"
#include "util/tls.h"

bool
net_init(void) {
    return true;
}

void
net_cleanup(void) {
}

static inline bool
sc_raw_socket_close(sc_raw_socket raw_sock) {
    return !close(raw_sock);
}

static void
set_nosigpipe(sc_raw_socket raw_sock) {
#ifdef SO_NOSIGPIPE
    int nosigpipe = 1;
    setsockopt(raw_sock, SOL_SOCKET, SO_NOSIGPIPE, &nosigpipe, sizeof(nosigpipe));
#else
    (void) raw_sock;
#endif
}

static inline sc_socket
wrap(sc_raw_socket sock) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    if (sock == SC_RAW_SOCKET_NONE) {
        return SC_SOCKET_NONE;
    }

    set_nosigpipe(sock);

    struct sc_socket_wrapper *socket = malloc(sizeof(*socket));
    if (!socket) {
        LOG_OOM();
        sc_raw_socket_close(sock);
        return SC_SOCKET_NONE;
    }

    if (pthread_mutex_init(&socket->tls_lock, NULL) != 0) {
        free(socket);
        sc_raw_socket_close(sock);
        return SC_SOCKET_NONE;
    }

    socket->socket = sock;
    socket->closed = (atomic_flag) ATOMIC_FLAG_INIT;
    atomic_init(&socket->interrupted, false);
    atomic_init(&socket->listening, false);
    atomic_init(&socket->blocking_connect, false);
    atomic_init(&socket->tls, NULL);

    return socket;
#else
    if (sock != SC_RAW_SOCKET_NONE) {
        set_nosigpipe(sock);
    }
    return sock;
#endif
}

static inline sc_raw_socket
unwrap(sc_socket socket) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    if (socket == SC_SOCKET_NONE) {
        return SC_RAW_SOCKET_NONE;
    }

    return socket->socket;
#else
    return socket;
#endif
}

#ifndef HAVE_SOCK_CLOEXEC
// If SOCK_CLOEXEC does not exist, the flag must be set manually once the
// socket is created
static bool
set_cloexec_flag(sc_raw_socket raw_sock) {
    if (fcntl(raw_sock, F_SETFD, FD_CLOEXEC) == -1) {
        perror("fcntl F_SETFD");
        return false;
    }
    return true;
}
#endif

static void
net_perror(const char *s) {
    perror(s);
}

static int64_t
net_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

sc_socket
net_socket(void) {
#ifdef HAVE_SOCK_CLOEXEC
    sc_raw_socket raw_sock = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
#else
    sc_raw_socket raw_sock = socket(AF_INET, SOCK_STREAM, 0);
    if (raw_sock != SC_RAW_SOCKET_NONE && !set_cloexec_flag(raw_sock)) {
        sc_raw_socket_close(raw_sock);
        return SC_SOCKET_NONE;
    }
#endif

    sc_socket sock = wrap(raw_sock);
    if (sock == SC_SOCKET_NONE) {
        net_perror("socket");
    }
    return sock;
}

bool
net_connect_timeout(sc_socket socket, uint32_t addr, uint16_t port, int timeout_ms) {
    sc_raw_socket raw_sock = unwrap(socket);

#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
        return false;
    }
#endif

    SOCKADDR_IN sin;
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(addr);
    sin.sin_port = htons(port);

    if (timeout_ms <= 0) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
        atomic_store_explicit(&socket->blocking_connect, true, memory_order_release);
        if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
            atomic_store_explicit(&socket->blocking_connect, false, memory_order_release);
            return false;
        }
#endif
        int rc = connect(raw_sock, (SOCKADDR *) &sin, sizeof(sin));
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
        atomic_store_explicit(&socket->blocking_connect, false, memory_order_release);
        if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
            return false;
        }
#endif
        if (rc == SOCKET_ERROR) {
            net_perror("connect");
            return false;
        }
        return true;
    }

    int flags = fcntl(raw_sock, F_GETFL, 0);
    if (flags != -1) {
        fcntl(raw_sock, F_SETFL, flags | O_NONBLOCK);
    }

    int res = connect(raw_sock, (SOCKADDR *) &sin, sizeof(sin));
    if (res < 0) {
        if (errno == EINPROGRESS) {
            int64_t deadline = net_now_ms() + timeout_ms;
            for (;;) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
                if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
                    if (flags != -1) {
                        fcntl(raw_sock, F_SETFL, flags);
                    }
                    return false;
                }
#endif
                int64_t left = deadline - net_now_ms();
                if (left <= 0) {
                    break;
                }
                int wait_ms = left > 0x7FFFFFFF ? 0x7FFFFFFF : (int) left;
                struct pollfd pfd = {
                    .fd = raw_sock,
                    .events = POLLOUT,
                    .revents = 0,
                };
                int poll_res = poll(&pfd, 1, wait_ms);
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
                if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
                    if (flags != -1) {
                        fcntl(raw_sock, F_SETFL, flags);
                    }
                    return false;
                }
#endif
                if (poll_res < 0 && errno == EINTR) {
                    continue;
                }
                if (poll_res > 0 && (pfd.revents & POLLOUT)) {
                    int err = 0;
                    socklen_t len = sizeof(err);
                    if (getsockopt(raw_sock, SOL_SOCKET, SO_ERROR, &err, &len) == 0 && err == 0) {
                        if (flags != -1) {
                            fcntl(raw_sock, F_SETFL, flags);
                        }
                        return true;
                    }
                }
                break;
            }
        }
        if (flags != -1) {
            fcntl(raw_sock, F_SETFL, flags);
        }
        return false;
    }

    if (flags != -1) {
        fcntl(raw_sock, F_SETFL, flags);
    }
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
        return false;
    }
#endif
    return true;
}

bool
net_connect(sc_socket socket, uint32_t addr, uint16_t port) {
    return net_connect_timeout(socket, addr, port, 0);
}

bool
net_listen(sc_socket server_socket, uint32_t addr, uint16_t port, int backlog) {
    sc_raw_socket raw_sock = unwrap(server_socket);

    int reuse = 1;
    if (setsockopt(raw_sock, SOL_SOCKET, SO_REUSEADDR, (const void *) &reuse,
                   sizeof(reuse)) == -1) {
        net_perror("setsockopt(SO_REUSEADDR)");
    }

    SOCKADDR_IN sin;
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(addr); // htonl() harmless on INADDR_ANY
    sin.sin_port = htons(port);

    if (bind(raw_sock, (SOCKADDR *) &sin, sizeof(sin)) == SOCKET_ERROR) {
        net_perror("bind");
        return false;
    }

    if (listen(raw_sock, backlog) == SOCKET_ERROR) {
        net_perror("listen");
        return false;
    }

#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    atomic_store_explicit(&server_socket->listening, true, memory_order_release);
#endif

    return true;
}

sc_socket
net_accept(sc_socket server_socket) {
    sc_raw_socket raw_server_socket = unwrap(server_socket);

    SOCKADDR_IN csin;
    socklen_t sinsize = sizeof(csin);

#ifdef HAVE_SOCK_CLOEXEC
    sc_raw_socket raw_sock =
        accept4(raw_server_socket, (SOCKADDR *) &csin, &sinsize, SOCK_CLOEXEC);
#else
    sc_raw_socket raw_sock =
        accept(raw_server_socket, (SOCKADDR *) &csin, &sinsize);
    if (raw_sock != SC_RAW_SOCKET_NONE && !set_cloexec_flag(raw_sock)) {
        sc_raw_socket_close(raw_sock);
        return SC_SOCKET_NONE;
    }
#endif

    return wrap(raw_sock);
}

ssize_t
net_recv(sc_socket socket, void *buf, size_t len) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    struct sc_tls_conn *tls =
        atomic_load_explicit(&socket->tls, memory_order_acquire);
    if (tls) {
        return sc_tls_recv(tls, buf, len);
    }
    if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
        return -1;
    }
#endif
    sc_raw_socket raw_sock = unwrap(socket);
    return recv(raw_sock, buf, len, 0);
}

ssize_t
net_recv_all(sc_socket socket, void *buf, size_t len) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    struct sc_tls_conn *tls =
        atomic_load_explicit(&socket->tls, memory_order_acquire);
    if (tls) {
        return sc_tls_recv_all(tls, buf, len);
    }
#endif
    if (len == 0) {
        return 0;
    }
    sc_raw_socket raw_sock = unwrap(socket);
    size_t received = 0;
    uint8_t *p = buf;
    while (received < len) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
        if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
            return received ? (ssize_t) received : -1;
        }
#endif
        ssize_t r = recv(raw_sock, p + received, len - received, 0);
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            return received ? (ssize_t) received : -1;
        }
        if (r == 0) {
            return (ssize_t) received;
        }
        received += (size_t) r;
    }
    return (ssize_t) received;
}

ssize_t
net_send(sc_socket socket, const void *buf, size_t len) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    struct sc_tls_conn *tls =
        atomic_load_explicit(&socket->tls, memory_order_acquire);
    if (tls) {
        return sc_tls_send(tls, buf, len);
    }
    if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
        return -1;
    }
#endif
    sc_raw_socket raw_sock = unwrap(socket);
    return send(raw_sock, buf, len, 0);
}

ssize_t
net_send_all(sc_socket socket, const void *buf, size_t len) {
    size_t copied = 0;
    while (len > 0) {
        ssize_t w = net_send(socket, buf, len);
        if (w <= 0) {
            if (w < 0 && errno == EINTR) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
                if (!atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
                    continue;
                }
#else
                continue;
#endif
            }
            return copied ? (ssize_t) copied : -1;
        }
        len -= (size_t) w;
        buf = (const char *) buf + w;
        copied += (size_t) w;
    }
    return (ssize_t) copied;
}

bool
net_interrupt(sc_socket socket) {
    assert(socket != SC_SOCKET_NONE);

    sc_raw_socket raw_sock = unwrap(socket);

#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    pthread_mutex_lock(&socket->tls_lock);
    atomic_store_explicit(&socket->interrupted, true, memory_order_release);
    struct sc_tls_conn *tls =
        atomic_load_explicit(&socket->tls, memory_order_relaxed);
    if (tls) {
        sc_tls_interrupt(tls);
        pthread_mutex_unlock(&socket->tls_lock);
        return !shutdown(raw_sock, SHUT_RDWR);
    }
    pthread_mutex_unlock(&socket->tls_lock);
    if (shutdown(raw_sock, SHUT_RDWR) == 0) {
        return true;
    }
    if ((atomic_load_explicit(&socket->listening, memory_order_acquire)
            || atomic_load_explicit(&socket->blocking_connect, memory_order_acquire))
            && !atomic_flag_test_and_set(&socket->closed)) {
        return sc_raw_socket_close(raw_sock);
    }
    return false;
#else
    return !shutdown(raw_sock, SHUT_RDWR);
#endif
}

bool
net_shutdown(sc_socket socket) {
    assert(socket != SC_SOCKET_NONE);

    sc_raw_socket raw_sock = unwrap(socket);

#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    pthread_mutex_lock(&socket->tls_lock);
    atomic_store_explicit(&socket->interrupted, true, memory_order_release);
    struct sc_tls_conn *tls =
        atomic_load_explicit(&socket->tls, memory_order_relaxed);
    if (tls) {
        sc_tls_interrupt(tls);
    }
    pthread_mutex_unlock(&socket->tls_lock);
#endif
    return !shutdown(raw_sock, SHUT_RDWR);
}

bool
net_close(sc_socket socket) {
    sc_raw_socket raw_sock = unwrap(socket);

#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    pthread_mutex_lock(&socket->tls_lock);
    struct sc_tls_conn *tls = atomic_exchange(&socket->tls, NULL);
    pthread_mutex_unlock(&socket->tls_lock);
    if (tls) {
        sc_tls_destroy(tls);
    }
    bool ret = true;
    if (!atomic_flag_test_and_set(&socket->closed)) {
        ret = sc_raw_socket_close(raw_sock);
    }
    pthread_mutex_destroy(&socket->tls_lock);
    free(socket);
    return ret;
#else
    return sc_raw_socket_close(raw_sock);
#endif
}

bool
net_set_tcp_nodelay(sc_socket socket, bool tcp_nodelay) {
    sc_raw_socket raw_sock = unwrap(socket);

    int value = tcp_nodelay ? 1 : 0;
    int ret = setsockopt(raw_sock, IPPROTO_TCP, TCP_NODELAY,
                         (const void *) &value, sizeof(value));
    if (ret == -1) {
        net_perror("setsockopt(TCP_NODELAY)");
        return false;
    }

#if defined(IPTOS_LOWDELAY) && defined(IPPROTO_IP) && defined(IP_TOS)
    if (tcp_nodelay) {
        int tos = IPTOS_LOWDELAY;
        setsockopt(raw_sock, IPPROTO_IP, IP_TOS, (const void *) &tos, sizeof(tos));
    }
#endif

    // Expand socket receive and send buffers to 512 KB to avoid TCP window collapse during 1080p60 bursts
    int buf_size = 512 * 1024;
    setsockopt(raw_sock, SOL_SOCKET, SO_RCVBUF, (const void *) &buf_size, sizeof(buf_size));
    setsockopt(raw_sock, SOL_SOCKET, SO_SNDBUF, (const void *) &buf_size, sizeof(buf_size));

    assert(ret == 0);
    return true;
}

bool
net_parse_ipv4(const char *s, uint32_t *ipv4) {
    struct in_addr addr;
    if (!inet_pton(AF_INET, s, &addr)) {
        LOGE("Invalid IPv4 address: %s", s);
        return false;
    }

    *ipv4 = ntohl(addr.s_addr);
    return true;
}

bool
net_resolve_ipv4(const char *host, uint32_t *ipv4) {
    struct in_addr addr;
    if (inet_pton(AF_INET, host, &addr) == 1) {
        *ipv4 = ntohl(addr.s_addr);
        return true;
    }

    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;

    struct addrinfo *res = NULL;
    int err = getaddrinfo(host, NULL, &hints, &res);
    if (err != 0 || !res) {
        LOGE("Could not resolve host '%s': %s", host, gai_strerror(err));
        return false;
    }

    struct sockaddr_in *sin = (struct sockaddr_in *) res->ai_addr;
    *ipv4 = ntohl(sin->sin_addr.s_addr);
    freeaddrinfo(res);
    return true;
}

bool
net_upgrade_tls(sc_socket socket, struct sc_tls_ctx *ctx, int timeout_ms) {
#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
    assert(socket != SC_SOCKET_NONE);
    assert(atomic_load(&socket->tls) == NULL);

    struct sc_tls_conn *tls = sc_tls_conn_create(socket->socket, ctx);
    if (!tls) {
        return false;
    }

    pthread_mutex_lock(&socket->tls_lock);
    if (atomic_load_explicit(&socket->interrupted, memory_order_acquire)) {
        pthread_mutex_unlock(&socket->tls_lock);
        sc_tls_destroy(tls);
        return false;
    }
    atomic_store_explicit(&socket->tls, tls, memory_order_release);
    pthread_mutex_unlock(&socket->tls_lock);

    if (!sc_tls_conn_handshake(tls, ctx, timeout_ms)) {
        pthread_mutex_lock(&socket->tls_lock);
        atomic_store_explicit(&socket->tls, NULL, memory_order_release);
        pthread_mutex_unlock(&socket->tls_lock);
        sc_tls_destroy(tls);
        return false;
    }

    return true;
#else
    (void) socket;
    (void) ctx;
    (void) timeout_ms;
    return false;
#endif
}

bool
net_socketpair(sc_socket *sv0, sc_socket *sv1) {
    assert(sv0);
    assert(sv1);
#ifndef _WIN32
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) < 0) {
        perror("socketpair");
        return false;
    }
#ifndef HAVE_SOCK_CLOEXEC
    set_cloexec_flag(sv[0]);
    set_cloexec_flag(sv[1]);
#endif
    int bufsize = 1024 * 1024;
    setsockopt(sv[0], SOL_SOCKET, SO_RCVBUF, &bufsize, sizeof(bufsize));
    setsockopt(sv[0], SOL_SOCKET, SO_SNDBUF, &bufsize, sizeof(bufsize));
    setsockopt(sv[1], SOL_SOCKET, SO_RCVBUF, &bufsize, sizeof(bufsize));
    setsockopt(sv[1], SOL_SOCKET, SO_SNDBUF, &bufsize, sizeof(bufsize));
    set_nosigpipe(sv[0]);
    set_nosigpipe(sv[1]);

    *sv0 = wrap(sv[0]);
    *sv1 = wrap(sv[1]);
    if (!*sv0 || !*sv1) {
        if (*sv0) {
            net_close(*sv0);
            *sv0 = SC_SOCKET_NONE;
        }
        if (*sv1) {
            net_close(*sv1);
            *sv1 = SC_SOCKET_NONE;
        }
        return false;
    }
    return true;
#else
    sc_socket listener = net_socket();
    if (listener == SC_SOCKET_NONE) {
        return false;
    }
    if (!net_listen(listener, IPV4_LOCALHOST, 0, 1)) {
        net_close(listener);
        return false;
    }

    sc_raw_socket raw_listener = unwrap(listener);
    SOCKADDR_IN sin;
    socklen_t len = sizeof(sin);
    if (getsockname(raw_listener, (SOCKADDR *) &sin, &len) < 0) {
        net_close(listener);
        return false;
    }
    uint16_t port = ntohs(sin.sin_port);

    sc_socket s0 = net_socket();
    if (s0 == SC_SOCKET_NONE) {
        net_close(listener);
        return false;
    }
    if (!net_connect(s0, IPV4_LOCALHOST, port)) {
        net_close(s0);
        net_close(listener);
        return false;
    }

    sc_socket s1 = net_accept(listener);
    net_close(listener);
    if (s1 == SC_SOCKET_NONE) {
        net_close(s0);
        return false;
    }

    net_set_tcp_nodelay(s0, true);
    net_set_tcp_nodelay(s1, true);

    *sv0 = s0;
    *sv1 = s1;
    return true;
#endif
}
