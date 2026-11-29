#pragma once
#include "common.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

typedef int sc_raw_socket;
#define SC_RAW_SOCKET_NONE -1

#define SC_SOCKET_CLOSE_ON_INTERRUPT

struct sc_tls_ctx;
struct sc_tls_conn;

#ifdef SC_SOCKET_CLOSE_ON_INTERRUPT
# include <pthread.h>
# include <stdatomic.h>
# define SC_SOCKET_NONE NULL
typedef struct sc_socket_wrapper {
  sc_raw_socket socket;
  atomic_flag closed;
  pthread_mutex_t tls_lock;
  atomic_bool interrupted;
  atomic_bool listening;
  atomic_bool blocking_connect;
  _Atomic(struct sc_tls_conn *) tls;
} *sc_socket;
#else
# define SC_SOCKET_NONE -1
typedef sc_raw_socket sc_socket;
#endif

#define IPV4_LOCALHOST 0x7F000001

bool
net_init(void);

void
net_cleanup(void);

sc_socket
net_socket(void);

bool
net_connect_timeout(sc_socket socket, uint32_t addr, uint16_t port, int timeout_ms);

bool
net_connect(sc_socket socket, uint32_t addr, uint16_t port);

bool
net_listen(sc_socket server_socket, uint32_t addr, uint16_t port, int backlog);

sc_socket
net_accept(sc_socket server_socket);

// the _all versions wait/retry until len bytes have been written/read
ssize_t
net_recv(sc_socket socket, void *buf, size_t len);

ssize_t
net_recv_all(sc_socket socket, void *buf, size_t len);

ssize_t
net_send(sc_socket socket, const void *buf, size_t len);

ssize_t
net_send_all(sc_socket socket, const void *buf, size_t len);

// Shutdown the socket (or close on Windows) so that any blocking send() or
// recv() are interrupted.
bool
net_interrupt(sc_socket socket);

// Shutdown a connected socket without closing its underlying descriptor.
// Useful when multiple threads may still hold references until net_close().
bool
net_shutdown(sc_socket socket);

// Close the socket.
// A socket must always be closed, even if net_interrupt() has been called.
bool
net_close(sc_socket socket);

// Disable Nagle's algorithm (if tcp_nodelay is true)
bool
net_set_tcp_nodelay(sc_socket socket, bool tcp_nodelay);

/**
 * Parse `ip` "xxx.xxx.xxx.xxx" to an IPv4 host representation
 */
bool
net_parse_ipv4(const char *ip, uint32_t *ipv4);

/**
 * Resolve an IPv4 address or hostname to an IPv4 host representation
 */
bool
net_resolve_ipv4(const char *host, uint32_t *ipv4);

/**
 * Create a bidirectional connected socketpair
 */
bool
net_socketpair(sc_socket *sv0, sc_socket *sv1);

/**
 * Upgrade a connected socket to pinned mutual-auth TLS 1.3
 */
bool
net_upgrade_tls(sc_socket socket, struct sc_tls_ctx *ctx, int timeout_ms);
