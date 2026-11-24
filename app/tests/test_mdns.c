#include "common.h"

#include <arpa/inet.h>
#include <assert.h>
#include <dns_sd.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "macos/net/mdns_macos.h"

static void
test_mdns_name_validation(void) {
    assert(sc_mdns_is_valid_name("s-0123456789abcdef"));
    assert(sc_mdns_is_valid_name("abc"));
    assert(sc_mdns_is_valid_name("a-1-b-2"));

    assert(!sc_mdns_is_valid_name(NULL));
    assert(!sc_mdns_is_valid_name(""));
    assert(!sc_mdns_is_valid_name("ab"));
    assert(!sc_mdns_is_valid_name("-leading"));
    assert(!sc_mdns_is_valid_name("trailing-"));
    assert(!sc_mdns_is_valid_name("Pixel 6a"));
    assert(!sc_mdns_is_valid_name("evil.local"));
    assert(!sc_mdns_is_valid_name("UPPER"));
    assert(!sc_mdns_is_valid_name("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")); // 33 chars
}

static void
test_mdns_rejects_invalid_and_times_out_cleanly(void) {
    struct sc_mdns_result res;
    assert(!sc_mdns_discover("Invalid Name!", 200, &res));
    assert(!sc_mdns_discover("s-nonexistent-999999", 150, &res));
}

static void
test_mdns_live_bonjour_register_and_discover(void) {
    char instance[32];
    snprintf(instance, sizeof(instance), "s-t%08x", (unsigned) getpid());

    DNSServiceRef reg_ref = NULL;
    DNSServiceErrorType err = DNSServiceRegister(
        &reg_ref,
        0,
        kDNSServiceInterfaceIndexLocalOnly,
        instance,
        SC_MDNS_SERVICE_TYPE,
        "local.",
        NULL,
        htons(27999),
        0,
        NULL,
        NULL,
        NULL);
    assert(err == kDNSServiceErr_NoError && reg_ref != NULL);

    struct sc_mdns_result res;
    bool ok = sc_mdns_discover(instance, 3000, &res);
    DNSServiceRefDeallocate(reg_ref);

    assert(ok);
    assert(strcmp(res.instance_name, instance) == 0);
    assert(res.port == 27999);
    assert(res.ipv4 != 0);
    assert(res.host[0] != '\0');
}

int
main(void) {
    test_mdns_name_validation();
    test_mdns_rejects_invalid_and_times_out_cleanly();
    test_mdns_live_bonjour_register_and_discover();
    return 0;
}
