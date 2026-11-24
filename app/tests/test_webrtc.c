#include "common.h"

#include <assert.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "macos/net/webrtc_bridge.h"

static void
test_webrtc_bridge_create_destroy(void) {
    // Null config should use defaults
    struct sc_webrtc_bridge *bridge = sc_webrtc_bridge_create(NULL);
    assert(bridge != NULL);
    sc_webrtc_bridge_destroy(bridge);

    // Null destroy should be safe
    sc_webrtc_bridge_destroy(NULL);
}

static void
test_webrtc_bridge_config(void) {
    struct sc_webrtc_config cfg = {
        .stun_server = "stun:stun.l.google.com:19302",
        .cloud_backend = "mock://test.local",
        .user_id = "test_user_123",
        .peer_device_id = "peer_device_abc",
        .timeout_ms = 5000,
    };

    struct sc_webrtc_bridge *bridge = sc_webrtc_bridge_create(&cfg);
    assert(bridge != NULL);
    sc_webrtc_bridge_destroy(bridge);
}

static void
test_webrtc_bridge_loopback_socket(void) {
    struct sc_webrtc_config cfg = {
        .stun_server = "stun:stun.l.google.com:19302",
        .cloud_backend = "mock://test.local",
        .user_id = "unit_test_room",
        .peer_device_id = "peer_android",
        .timeout_ms = 500, // Short timeout for mock mode
    };

    struct sc_webrtc_bridge *bridge = sc_webrtc_bridge_create(&cfg);
    assert(bridge != NULL);

    uint16_t port = 0;
    // In mock mode without a peer answering, start will fail on connect after gather
    // but the local ephemeral loopback port must have been assigned and listening!
    bool started = sc_webrtc_bridge_start(bridge, &port);
    (void) started; // May be false due to no mock answer

    assert(port > 0);

    // Test that the port is accessible on 127.0.0.1
    int sock = socket(AF_INET, SOCK_STREAM, 0);
    assert(sock >= 0);

    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sin.sin_port = htons(port);

    int ret = connect(sock, (struct sockaddr *)&sin, sizeof(sin));
    assert(ret == 0);
    close(sock);

    sc_webrtc_bridge_destroy(bridge);
}

static void
test_webrtc_bridge_null_peer_id_start(void) {
    // Specifically test that NULL peer_device_id and NULL config fields do not crash
    // with -[__NSPlaceholderDictionary initWithObjects:forKeys:count:]: attempt to insert nil object
    struct sc_webrtc_config cfg = {
        .stun_server = NULL,
        .cloud_backend = "mock://test.local",
        .user_id = NULL,
        .peer_device_id = NULL,
        .timeout_ms = 200,
    };

    struct sc_webrtc_bridge *bridge = sc_webrtc_bridge_create(&cfg);
    assert(bridge != NULL);

    uint16_t port = 0;
    // Calling start will trigger gather and exchange_signaling_cloud with mock backend.
    // This MUST NOT throw an Objective-C nil dictionary insertion exception!
    bool started = sc_webrtc_bridge_start(bridge, &port);
    (void) started;

    sc_webrtc_bridge_destroy(bridge);
}

static void
test_webrtc_bridge_cloud_backend_null_config(void) {
    // Specifically test that cloud HTTP backend path with NULL fields does not crash
    // with Objective-C dictionary insertion or invalid URL exception
    struct sc_webrtc_config cfg = {
        .stun_server = NULL,
        .cloud_backend = "http://127.0.0.1:9/mock_relay",
        .user_id = NULL,
        .peer_device_id = NULL,
        .timeout_ms = 100,
    };

    struct sc_webrtc_bridge *bridge = sc_webrtc_bridge_create(&cfg);
    assert(bridge != NULL);

    uint16_t port = 0;
    bool started = sc_webrtc_bridge_start(bridge, &port);
    (void) started;

    sc_webrtc_bridge_destroy(bridge);
}

static void
test_webrtc_bridge_special_chars_peer_id(void) {
    // Verify that special characters in peer_device_id and user_id are safely handled
    struct sc_webrtc_config cfg = {
        .stun_server = "stun:stun.l.google.com:19302",
        .cloud_backend = "mock://test.local",
        .user_id = "user+alias@domain.com with spaces",
        .peer_device_id = "Pixel 6a (test) #1",
        .timeout_ms = 200,
    };

    struct sc_webrtc_bridge *bridge = sc_webrtc_bridge_create(&cfg);
    assert(bridge != NULL);

    uint16_t port = 0;
    bool started = sc_webrtc_bridge_start(bridge, &port);
    (void) started;

    sc_webrtc_bridge_destroy(bridge);
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    test_webrtc_bridge_create_destroy();
    test_webrtc_bridge_config();
    test_webrtc_bridge_loopback_socket();
    test_webrtc_bridge_null_peer_id_start();
    test_webrtc_bridge_cloud_backend_null_config();
    test_webrtc_bridge_special_chars_peer_id();

    printf("test_webrtc: ALL TESTS PASSED\n");
    return 0;
}
