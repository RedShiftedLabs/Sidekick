#include "mdns_macos.h"

#include <dns_sd.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include "util/log.h"

static int64_t
now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

bool
sc_mdns_is_valid_name(const char *name) {
    if (!name) {
        return false;
    }
    size_t len = strlen(name);
    if (len < 3 || len > 32) {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        char c = name[i];
        bool alnum = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
        bool hyphen = (c == '-' && i > 0 && i < len - 1);
        if (!alnum && !hyphen) {
            return false;
        }
    }
    return true;
}

static bool
pump_service_ref(DNSServiceRef ref, int64_t deadline_ms, const bool *done) {
    int fd = DNSServiceRefSockFD(ref);
    if (fd < 0) {
        return false;
    }

    while (!*done) {
        int64_t left = deadline_ms - now_ms();
        if (left <= 0) {
            return false;
        }

        struct pollfd pfd = {
            .fd = fd,
            .events = POLLIN,
            .revents = 0,
        };
        int r = poll(&pfd, 1, (int) left);
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            return false;
        }
        if (r == 0) {
            return false;
        }
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            return false;
        }
        if (pfd.revents & POLLIN) {
            DNSServiceErrorType err = DNSServiceProcessResult(ref);
            if (err != kDNSServiceErr_NoError) {
                return false;
            }
        }
    }
    return true;
}

struct browse_state {
    bool done;
    bool found;
    uint32_t iface_idx;
    char service_name[64];
    char regtype[64];
    char domain[64];
};

static void DNSSD_API
browse_cb(DNSServiceRef sd_ref,
          DNSServiceFlags flags,
          uint32_t interface_index,
          DNSServiceErrorType error_code,
          const char *service_name,
          const char *regtype,
          const char *reply_domain,
          void *context) {
    (void) sd_ref;
    struct browse_state *st = context;
    if (error_code != kDNSServiceErr_NoError) {
        st->done = true;
        return;
    }
    if (!(flags & kDNSServiceFlagsAdd)) {
        return;
    }
    if (!service_name || !sc_mdns_is_valid_name(service_name)) {
        return;
    }

    st->iface_idx = interface_index;
    snprintf(st->service_name, sizeof(st->service_name), "%s", service_name);
    snprintf(st->regtype, sizeof(st->regtype), "%s",
             regtype ? regtype : SC_MDNS_SERVICE_TYPE);
    snprintf(st->domain, sizeof(st->domain), "%s",
             reply_domain ? reply_domain : "local.");
    st->found = true;
    st->done = true;
}

struct resolve_state {
    bool done;
    bool found;
    uint32_t iface_idx;
    uint16_t port;
    char hosttarget[256];
};

static void DNSSD_API
resolve_cb(DNSServiceRef sd_ref,
           DNSServiceFlags flags,
           uint32_t interface_index,
           DNSServiceErrorType error_code,
           const char *fullname,
           const char *hosttarget,
           uint16_t port,
           uint16_t txt_len,
           const unsigned char *txt_record,
           void *context) {
    (void) sd_ref;
    (void) flags;
    (void) fullname;
    (void) txt_len;
    (void) txt_record;

    struct resolve_state *st = context;
    if (error_code != kDNSServiceErr_NoError || !hosttarget ||
        hosttarget[0] == '\0' || port == 0) {
        st->done = true;
        return;
    }

    st->iface_idx = interface_index;
    st->port = ntohs(port);
    snprintf(st->hosttarget, sizeof(st->hosttarget), "%s", hosttarget);
    st->found = true;
    st->done = true;
}

struct addr_state {
    bool done;
    bool found;
    uint32_t ipv4;
    char host[INET_ADDRSTRLEN];
};

static void DNSSD_API
addr_cb(DNSServiceRef sd_ref,
        DNSServiceFlags flags,
        uint32_t interface_index,
        DNSServiceErrorType error_code,
        const char *hostname,
        const struct sockaddr *address,
        uint32_t ttl,
        void *context) {
    (void) sd_ref;
    (void) interface_index;
    (void) hostname;
    (void) ttl;

    struct addr_state *st = context;
    if (error_code != kDNSServiceErr_NoError) {
        st->done = true;
        return;
    }
    if (!(flags & kDNSServiceFlagsAdd) || !address ||
        address->sa_family != AF_INET) {
        if (!(flags & kDNSServiceFlagsMoreComing) && st->found) {
            st->done = true;
        }
        return;
    }

    const struct sockaddr_in *sin = (const struct sockaddr_in *) address;
    uint32_t ip_host = ntohl(sin->sin_addr.s_addr);
    if (ip_host == 0) {
        return;
    }

    bool is_loopback = (ip_host >> 24) == 127;
    bool is_link_local = (ip_host >> 16) == 0xA9FE; // 169.254.0.0/16
    bool preferred = !is_loopback && !is_link_local;
    // Always accept the first valid address, and prefer a routable LAN IPv4
    // over loopback/link-local if another record arrives immediately
    if (!st->found || preferred) {
        st->ipv4 = ip_host;
        if (inet_ntop(AF_INET, &sin->sin_addr, st->host, sizeof(st->host))) {
            st->found = true;
        }
    }
    if (st->found && (preferred || !(flags & kDNSServiceFlagsMoreComing))) {
        st->done = true;
    }
}

bool
sc_mdns_discover(const char *expected_instance,
                 int timeout_ms,
                 struct sc_mdns_result *out) {
    if (!out) {
        return false;
    }
    memset(out, 0, sizeof(*out));

    int64_t start_ms = now_ms();
    int effective_timeout = timeout_ms > 0 ? timeout_ms : SC_MDNS_DEFAULT_TIMEOUT_MS;
    int64_t deadline_ms = start_ms + effective_timeout;

    char instance_buf[64] = {0};
    char regtype_buf[64] = SC_MDNS_SERVICE_TYPE;
    char domain_buf[64] = "local.";
    uint32_t iface_idx = kDNSServiceInterfaceIndexAny;

    if (expected_instance && expected_instance[0] != '\0') {
        if (!sc_mdns_is_valid_name(expected_instance)) {
            LOGE("Invalid anonymous mDNS instance name: '%s'", expected_instance);
            return false;
        }
        snprintf(instance_buf, sizeof(instance_buf), "%s", expected_instance);
    } else {
        struct browse_state bst = {0};
        DNSServiceRef browse_ref = NULL;
        DNSServiceErrorType err = DNSServiceBrowse(
            &browse_ref, 0, kDNSServiceInterfaceIndexAny,
            SC_MDNS_SERVICE_TYPE, "local.", browse_cb, &bst);
        if (err != kDNSServiceErr_NoError || !browse_ref) {
            LOGW("Bonjour browse failed (err=%d)", (int) err);
            return false;
        }
        pump_service_ref(browse_ref, deadline_ms, &bst.done);
        DNSServiceRefDeallocate(browse_ref);

        if (!bst.found) {
            return false;
        }
        iface_idx = bst.iface_idx;
        snprintf(instance_buf, sizeof(instance_buf), "%s", bst.service_name);
        snprintf(regtype_buf, sizeof(regtype_buf), "%s", bst.regtype);
        snprintf(domain_buf, sizeof(domain_buf), "%s", bst.domain);
    }

    struct resolve_state rst = {0};
    DNSServiceRef resolve_ref = NULL;
    DNSServiceErrorType err = DNSServiceResolve(
        &resolve_ref, 0, iface_idx, instance_buf, regtype_buf, domain_buf,
        resolve_cb, &rst);
    if (err != kDNSServiceErr_NoError || !resolve_ref) {
        LOGW("Bonjour resolve failed for '%s' (err=%d)", instance_buf, (int) err);
        return false;
    }
    pump_service_ref(resolve_ref, deadline_ms, &rst.done);
    DNSServiceRefDeallocate(resolve_ref);

    if (!rst.found) {
        return false;
    }

    struct addr_state ast = {0};
    DNSServiceRef addr_ref = NULL;
    err = DNSServiceGetAddrInfo(
        &addr_ref, 0, rst.iface_idx, kDNSServiceProtocol_IPv4,
        rst.hosttarget, addr_cb, &ast);
    if (err != kDNSServiceErr_NoError || !addr_ref) {
        LOGW("Bonjour address resolution failed for '%s' (err=%d)",
             rst.hosttarget, (int) err);
        return false;
    }
    pump_service_ref(addr_ref, deadline_ms, &ast.done);
    DNSServiceRefDeallocate(addr_ref);

    if (!ast.found) {
        return false;
    }

    snprintf(out->host, sizeof(out->host), "%s", ast.host);
    out->ipv4 = ast.ipv4;
    out->port = rst.port;
    snprintf(out->instance_name, sizeof(out->instance_name), "%s", instance_buf);
    out->elapsed_ms = now_ms() - start_ms;
    return true;
}
