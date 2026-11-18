#ifndef SC_MDNS_MACOS_H
#define SC_MDNS_MACOS_H

#include "common.h"

#include <arpa/inet.h>
#include <stdbool.h>
#include <stdint.h>

#define SC_MDNS_SERVICE_TYPE "_scrcpy-tls._tcp."
#define SC_MDNS_DEFAULT_TIMEOUT_MS 3000
#define SC_MDNS_FALLBACK_TIMEOUT_MS 1500

struct sc_mdns_result {
    char host[INET_ADDRSTRLEN];
    uint32_t ipv4; // host byte order (same convention as net_resolve_ipv4)
    uint16_t port; // host byte order
    char instance_name[64];
    int64_t elapsed_ms;
};

/**
 * Validate an anonymous mDNS instance label (3..32 chars, [a-z0-9-],
 * no leading/trailing hyphen, no dots or personal metadata).
 */
bool
sc_mdns_is_valid_name(const char *name);

/**
 * Discover an anonymous scrcpy TLS daemon on the local network via macOS
 * Bonjour (dns_sd).
 *
 * If expected_instance is non-NULL and non-empty, resolves that exact
 * anonymous instance directly (skipping the browse round-trip).
 * Otherwise browses _scrcpy-tls._tcp. in local. and resolves the first
 * valid anonymous service.
 *
 * SECURITY NOTE: Discovery results are strictly untrusted hints; callers
 * MUST still authenticate the peer over TLS 1.3 mTLS with SPKI pinning.
 */
bool
sc_mdns_discover(const char *expected_instance,
                 int timeout_ms,
                 struct sc_mdns_result *out);

#endif
