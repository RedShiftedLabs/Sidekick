#import "p2p_macos.h"

#import <CoreBluetooth/CoreBluetooth.h>
#import <CoreWLAN/CoreWLAN.h>
#import <Foundation/Foundation.h>

#include <arpa/inet.h>
#include <errno.h>
#include <ifaddrs.h>
#include <inttypes.h>
#include <net/if.h>
#include <net/route.h>
#include <netinet/in.h>
#include <openssl/crypto.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/sysctl.h>
#include <time.h>
#include <unistd.h>

#include "util/log.h"
#include "util/tick.h"

typedef NS_ENUM(NSInteger, ScP2pBleState) {
    ScP2pBleStateScanning = 0,
    ScP2pBleStateConnecting,
    ScP2pBleStateDiscoveringServices,
    ScP2pBleStateDiscoveringChars,
    ScP2pBleStateSubscribing,
    ScP2pBleStateReadingChallenge,
    ScP2pBleStateWaitingResponse,
    ScP2pBleStateDone,
};

@interface ScP2pBleClient : NSObject <CBCentralManagerDelegate, CBPeripheralDelegate>
@property (nonatomic, strong) dispatch_queue_t queue;
@property (nonatomic, strong) CBCentralManager *central;
@property (nonatomic, strong) CBPeripheral *peripheral;
@property (nonatomic, strong) CBCharacteristic *challengeChar;
@property (nonatomic, strong) CBCharacteristic *commandChar;
@property (nonatomic, strong) dispatch_semaphore_t doneSem;
@property (nonatomic, assign) BOOL succeeded;
@property (nonatomic, assign) BOOL transientError;
@property (nonatomic, copy) NSString *errorMessage;
@property (nonatomic, copy) NSString *counterPath;
@property (nonatomic, assign) struct sc_p2p_response response;
@property (nonatomic, assign) struct sc_p2p_credentials credentials;
@property (nonatomic, assign) sc_tick startTick;
@property (nonatomic, assign) sc_tick matchTick;
@property (nonatomic, assign) sc_tick doneTick;
@end

@implementation ScP2pBleClient {
    uint8_t _bleKey[SC_P2P_KEY_LEN];
    uint8_t _challenge[SC_P2P_CHALLENGE_LEN];
    uint8_t _clientNonce[SC_P2P_NONCE_LEN];
    uint64_t _counter;
    uint8_t _opcode;
    CBUUID *_advUuid;
    CBUUID *_svcUuid;
    CBUUID *_chUuid;
    CBUUID *_cmdUuid;
    ScP2pBleState _state;
    BOOL _notifyReady;
    BOOL _finished;
    NSData *_pendingCmdData;
}

- (instancetype)initWithBleKey:(const uint8_t[SC_P2P_KEY_LEN])key
                        opcode:(uint8_t)opcode
                   counterPath:(const char *)counterPath {
    self = [super init];
    if (self) {
        memcpy(_bleKey, key, SC_P2P_KEY_LEN);
        _opcode = opcode;
        _queue = dispatch_queue_create("com.genymobile.scrcpy.blep2p", DISPATCH_QUEUE_SERIAL);
        _doneSem = dispatch_semaphore_create(0);
        _advUuid = [CBUUID UUIDWithString:@SC_P2P_ADV_UUID_16];
        _svcUuid = [CBUUID UUIDWithString:@SC_P2P_GATT_SERVICE_UUID];
        _chUuid = [CBUUID UUIDWithString:@SC_P2P_GATT_CHALLENGE_UUID];
        _cmdUuid = [CBUUID UUIDWithString:@SC_P2P_GATT_COMMAND_UUID];
        _startTick = sc_tick_now();
        if (counterPath) {
            _counterPath = [NSString stringWithUTF8String:counterPath];
        }
    }
    return self;
}

- (void)dealloc {
    OPENSSL_cleanse(_bleKey, sizeof(_bleKey));
    OPENSSL_cleanse(_challenge, sizeof(_challenge));
    OPENSSL_cleanse(_clientNonce, sizeof(_clientNonce));
    OPENSSL_cleanse(&_credentials, sizeof(_credentials));
}

- (void)finishWithSuccess:(BOOL)ok transient:(BOOL)transient error:(NSString *)err {
    if (_finished) {
        return;
    }
    _finished = YES;
    _state = ScP2pBleStateDone;
    _succeeded = ok;
    _transientError = transient;
    _errorMessage = err;
    _doneTick = sc_tick_now();
    if (_peripheral) {
        _peripheral.delegate = nil;
    }
    if (_central) {
        [_central stopScan];
        if (_peripheral) {
            [_central cancelPeripheralConnection:_peripheral];
        }
        _central.delegate = nil;
    }
    dispatch_semaphore_signal(_doneSem);
}

- (void)start {
    _startTick = sc_tick_now();
    _central = [[CBCentralManager alloc] initWithDelegate:self queue:_queue];
}

- (void)stopSync {
    dispatch_sync(_queue, ^{
        [self finishWithSuccess:NO transient:YES error:@"BLE P2P handoff timed out"];
    });
}

- (void)centralManagerDidUpdateState:(CBCentralManager *)central {
    if (_finished) {
        return;
    }
    if (central.state == CBManagerStatePoweredOn) {
        if (_opcode == SC_P2P_OPCODE_START_P2P) {
            LOGI("Scanning BLE for paired phone's rotating identifier...");
        }
        [central scanForPeripheralsWithServices:nil
                                        options:@{CBCentralManagerScanOptionAllowDuplicatesKey: @YES}];
    } else if (central.state == CBManagerStateUnauthorized) {
        [self finishWithSuccess:NO
                      transient:NO
                          error:@"Bluetooth permission denied on macOS (grant in System Settings > Privacy & Security > Bluetooth)"];
    } else if (central.state == CBManagerStatePoweredOff) {
        [self finishWithSuccess:NO transient:NO error:@"Bluetooth is turned off on Mac"];
    } else if (central.state == CBManagerStateUnsupported) {
        [self finishWithSuccess:NO transient:NO error:@"Bluetooth LE unsupported on Mac"];
    }
}

- (void)centralManager:(CBCentralManager *)central
 didDiscoverPeripheral:(CBPeripheral *)peripheral
     advertisementData:(NSDictionary<NSString *, id> *)advertisementData
                  RSSI:(NSNumber *)RSSI {
    (void) RSSI;
    if (_finished || _state != ScP2pBleStateScanning) {
        return;
    }

    NSDictionary<CBUUID *, NSData *> *serviceData =
        advertisementData[CBAdvertisementDataServiceDataKey];
    if (!serviceData) {
        return;
    }

    NSData *rpiData = serviceData[_advUuid];
    if (!rpiData || rpiData.length != SC_P2P_RPI_LEN) {
        return;
    }

    int64_t nowSec = (int64_t) time(NULL);
    if (!sc_p2p_match_rpi(_bleKey, (const uint8_t *) rpiData.bytes, nowSec)) {
        return;
    }

    _matchTick = sc_tick_now();
    if (_opcode == SC_P2P_OPCODE_START_P2P) {
        LOGI("Matched paired phone rotating BLE identifier in %" PRId64 " ms; initiating signed P2P wake...",
             SC_TICK_TO_MS(_matchTick - _startTick));
    }
    _state = ScP2pBleStateConnecting;
    _peripheral = peripheral;
    _peripheral.delegate = self;
    [central stopScan];
    [central connectPeripheral:peripheral options:nil];
}

- (void)centralManager:(CBCentralManager *)central
  didConnectPeripheral:(CBPeripheral *)peripheral {
    (void) central;
    if (_finished || _state != ScP2pBleStateConnecting) {
        return;
    }
    _state = ScP2pBleStateDiscoveringServices;
    [peripheral discoverServices:@[_svcUuid]];
}

- (void)centralManager:(CBCentralManager *)central
didFailToConnectPeripheral:(CBPeripheral *)peripheral
                 error:(NSError *)error {
    (void) central;
    (void) peripheral;
    [self finishWithSuccess:NO
                  transient:YES
                      error:[NSString stringWithFormat:@"BLE connect failed: %@",
                             error.localizedDescription ?: @"unknown"]];
}

- (void)centralManager:(CBCentralManager *)central
didDisconnectPeripheral:(CBPeripheral *)peripheral
                  error:(NSError *)error {
    (void) central;
    (void) peripheral;
    if (_finished) {
        return;
    }
    [self finishWithSuccess:NO
                  transient:YES
                      error:[NSString stringWithFormat:@"BLE peripheral disconnected mid-handshake: %@",
                             error.localizedDescription ?: @"link dropped"]];
}

- (void)peripheral:(CBPeripheral *)peripheral
didDiscoverServices:(NSError *)error {
    if (_finished) {
        return;
    }
    if (error) {
        [self finishWithSuccess:NO
                      transient:YES
                          error:[NSString stringWithFormat:@"GATT service discovery failed: %@",
                                 error.localizedDescription]];
        return;
    }
    for (CBService *svc in peripheral.services) {
        if ([svc.UUID isEqual:_svcUuid]) {
            _state = ScP2pBleStateDiscoveringChars;
            [peripheral discoverCharacteristics:@[_chUuid, _cmdUuid] forService:svc];
            return;
        }
    }
    [self finishWithSuccess:NO transient:YES error:@"Paired phone GATT P2P service not found"];
}

- (void)peripheral:(CBPeripheral *)peripheral
didDiscoverCharacteristicsForService:(CBService *)service
                               error:(NSError *)error {
    if (_finished || _state != ScP2pBleStateDiscoveringChars) {
        return;
    }
    if (error) {
        [self finishWithSuccess:NO
                      transient:YES
                          error:[NSString stringWithFormat:@"GATT char discovery failed: %@",
                                 error.localizedDescription]];
        return;
    }
    for (CBCharacteristic *c in service.characteristics) {
        if ([c.UUID isEqual:_chUuid]) {
            _challengeChar = c;
        } else if ([c.UUID isEqual:_cmdUuid]) {
            _commandChar = c;
        }
    }
    if (!_challengeChar || !_commandChar) {
        [self finishWithSuccess:NO transient:YES error:@"Missing GATT P2P characteristics"];
        return;
    }
    // Pipeline CCCD subscription and challenge read so CoreBluetooth sends them back-to-back
    _state = ScP2pBleStateSubscribing;
    [peripheral setNotifyValue:YES forCharacteristic:_commandChar];
    [peripheral readValueForCharacteristic:_challengeChar];
}

- (void)sendSignedCommandOnPeripheral:(CBPeripheral *)peripheral data:(NSData *)cmdData {
    _state = ScP2pBleStateWaitingResponse;
    BOOL canWriteNoRsp = (_commandChar.properties & CBCharacteristicPropertyWriteWithoutResponse) != 0
        && [peripheral maximumWriteValueLengthForType:CBCharacteristicWriteWithoutResponse] >= cmdData.length;
    CBCharacteristicWriteType writeType = canWriteNoRsp
        ? CBCharacteristicWriteWithoutResponse
        : CBCharacteristicWriteWithResponse;
    [peripheral writeValue:cmdData forCharacteristic:_commandChar type:writeType];
}

- (void)peripheral:(CBPeripheral *)peripheral
didUpdateNotificationStateForCharacteristic:(CBCharacteristic *)characteristic
                                      error:(NSError *)error {
    if (_finished || (_state != ScP2pBleStateSubscribing && _state != ScP2pBleStateReadingChallenge)) {
        return;
    }
    if (error || !characteristic.isNotifying) {
        [self finishWithSuccess:NO
                      transient:YES
                          error:[NSString stringWithFormat:@"Could not enable GATT notifications: %@",
                                 error ? error.localizedDescription : @"notifying state remained false"]];
        return;
    }
    _notifyReady = YES;
    if (_pendingCmdData) {
        NSData *cmdData = _pendingCmdData;
        _pendingCmdData = nil;
        [self sendSignedCommandOnPeripheral:peripheral data:cmdData];
    } else {
        _state = ScP2pBleStateReadingChallenge;
    }
}

- (void)peripheral:(CBPeripheral *)peripheral
didWriteValueForCharacteristic:(CBCharacteristic *)characteristic
                         error:(NSError *)error {
    (void) peripheral;
    (void) characteristic;
    if (_finished) {
        return;
    }
    if (error) {
        [self finishWithSuccess:NO
                      transient:YES
                          error:[NSString stringWithFormat:@"GATT command write failed: %@",
                                 error.localizedDescription]];
    }
}

- (void)peripheral:(CBPeripheral *)peripheral
didUpdateValueForCharacteristic:(CBCharacteristic *)characteristic
                          error:(NSError *)error {
    if (_finished) {
        return;
    }
    if (error) {
        [self finishWithSuccess:NO
                      transient:YES
                          error:[NSString stringWithFormat:@"GATT read/notify error: %@",
                                 error.localizedDescription]];
        return;
    }

    NSData *val = characteristic.value;
    if ([characteristic isEqual:_challengeChar]) {
        if (_state != ScP2pBleStateSubscribing && _state != ScP2pBleStateReadingChallenge) {
            return;
        }
        if (!val || val.length != SC_P2P_CHALLENGE_PAYLOAD_LEN) {
            [self finishWithSuccess:NO transient:YES error:@"Invalid BLE challenge payload length"];
            return;
        }
        uint64_t serverFloor = 0;
        if (!sc_p2p_parse_challenge((const uint8_t *) val.bytes, _challenge, &serverFloor)) {
            [self finishWithSuccess:NO transient:NO error:@"Failed to parse BLE challenge"];
            return;
        }
        if (!sc_p2p_random_nonce(_clientNonce)) {
            [self finishWithSuccess:NO transient:NO error:@"CSPRNG failed for BLE client nonce"];
            return;
        }
        _counter = sc_p2p_next_counter(_counterPath ? _counterPath.UTF8String : NULL, serverFloor);
        if (_counter == 0) {
            [self finishWithSuccess:NO transient:NO error:@"Monotonic BLE counter exhausted; re-pair over USB"];
            return;
        }

        uint8_t cmd[SC_P2P_COMMAND_PAYLOAD_LEN];
        if (!sc_p2p_sign_command(_bleKey, _opcode, _counter,
                                 _challenge, _clientNonce, cmd)) {
            [self finishWithSuccess:NO transient:NO error:@"Failed to sign BLE command"];
            return;
        }
        NSData *cmdData = [NSData dataWithBytes:cmd length:sizeof(cmd)];
        OPENSSL_cleanse(cmd, sizeof(cmd));
        if (_notifyReady) {
            [self sendSignedCommandOnPeripheral:peripheral data:cmdData];
        } else {
            _pendingCmdData = cmdData;
        }
        return;
    }

    if ([characteristic isEqual:_commandChar]) {
        if (_state != ScP2pBleStateWaitingResponse) {
            // Reject unsolicited notifications before a signed command is in flight
            return;
        }
        if (!val || val.length != SC_P2P_RESPONSE_PAYLOAD_LEN) {
            [self finishWithSuccess:NO transient:NO error:@"Invalid BLE response length"];
            return;
        }
        struct sc_p2p_response rsp;
        if (!sc_p2p_verify_response(_bleKey, (const uint8_t *) val.bytes,
                                    _challenge, _clientNonce, &rsp)) {
            [self finishWithSuccess:NO transient:NO error:@"BLE response MAC verification failed"];
            return;
        }
        if (rsp.status == SC_P2P_STATUS_ERR_DISARMED) {
            [self finishWithSuccess:NO transient:NO error:@"Phone daemon is disarmed (kill switch enabled)"];
            return;
        }
        if (rsp.status == SC_P2P_STATUS_ERR_BUSY) {
            [self finishWithSuccess:NO transient:NO error:@"Phone already has an active mirroring session"];
            return;
        }
        if (rsp.status == SC_P2P_STATUS_ERR_P2P_FAILED) {
            _response = rsp;
            NSString *msg;
            if (rsp.error_code != SC_P2P_ERR_NONE) {
                msg = [NSString stringWithFormat:@"Phone Wi-Fi Direct failed: %s (code=%u)",
                       sc_p2p_error_string(rsp.error_code), (unsigned) rsp.error_code];
            } else {
                msg = @"Phone rejected START_P2P (status=3; ensure phone Wi-Fi is ON and companion app is updated)";
            }
            [self finishWithSuccess:NO transient:NO error:msg];
            return;
        }
        if (rsp.status != SC_P2P_STATUS_OK) {
            [self finishWithSuccess:NO
                          transient:NO
                              error:[NSString stringWithFormat:@"Phone rejected BLE command (status=%u)",
                                     (unsigned) rsp.status]];
            return;
        }
        if (_opcode == SC_P2P_OPCODE_START_P2P) {
            if (!sc_p2p_derive_credentials(_bleKey, _challenge, _clientNonce, _counter, &_credentials)) {
                [self finishWithSuccess:NO transient:NO error:@"HKDF credential derivation failed"];
                return;
            }
        }
        _response = rsp;
        [self finishWithSuccess:YES transient:NO error:nil];
    }
}

@end

static bool
run_ble_exchange(const uint8_t ble_key[SC_P2P_KEY_LEN],
                 uint8_t opcode,
                 const char *counter_path,
                 int timeout_ms,
                 struct sc_p2p_response *out_rsp,
                 struct sc_p2p_credentials *out_creds,
                 int64_t *out_discover_ms,
                 int64_t *out_gatt_ms) {
    sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(timeout_ms);
    const int max_attempts = (opcode == SC_P2P_OPCODE_START_P2P) ? 2 : 1;

    for (int attempt = 1; attempt <= max_attempts; ++attempt) {
        int64_t remaining_ms = SC_TICK_TO_MS(deadline - sc_tick_now());
        if (remaining_ms <= 200) {
            LOGE("Signed BLE P2P discovery timed out after %d ms", timeout_ms);
            return false;
        }

        ScP2pBleClient *client = [[ScP2pBleClient alloc] initWithBleKey:ble_key
                                                                 opcode:opcode
                                                            counterPath:counter_path];
        [client start];

        dispatch_time_t waitTime = dispatch_time(
            DISPATCH_TIME_NOW, remaining_ms * NSEC_PER_MSEC);
        long waited = dispatch_semaphore_wait(client.doneSem, waitTime);
        if (waited != 0) {
            [client stopSync];
            LOGE("Signed BLE P2P discovery timed out after %d ms", timeout_ms);
            return false;
        }

        if (client.succeeded) {
            if (out_rsp) {
                *out_rsp = client.response;
            }
            if (out_creds) {
                *out_creds = client.credentials;
            }
            if (out_discover_ms) {
                *out_discover_ms = SC_TICK_TO_MS(client.matchTick - client.startTick);
            }
            if (out_gatt_ms) {
                *out_gatt_ms = SC_TICK_TO_MS(client.doneTick - client.matchTick);
            }
            return true;
        }

        const char *err = client.errorMessage ? client.errorMessage.UTF8String : "unknown";
        if (out_rsp && client.response.status != SC_P2P_STATUS_OK) {
            *out_rsp = client.response;
        }
        if (client.transientError && attempt < max_attempts) {
            LOGW("Transient BLE handshake error (%s); retrying once...", err);
            usleep(250 * 1000);
            continue;
        }

        if (client.response.status == SC_P2P_STATUS_ERR_P2P_FAILED
                && client.response.error_code == SC_P2P_ERR_HOTSPOT_ACTIVE) {
            LOGW("Signed BLE P2P: %s", err);
        } else {
            LOGE("Signed BLE P2P failed: %s", err);
        }
        return false;
    }
    return false;
}

/**
 * Wait for a local UP/RUNNING IPv4 interface to receive a DHCP lease in the same /24 subnet
 * as the phone's Wi-Fi Direct Group Owner IP (typically 192.168.49.x).
 *
 * Avoids sending a raw non-TLS TCP probe to the phone's mTLS port (which would otherwise be
 * logged as REJECTED_HANDSHAKE by TlsGate).
 */
static bool
wait_p2p_subnet_ready(const char *wifi_ifname,
                      uint32_t target_ipv4_host,
                      int timeout_ms,
                      uint32_t *out_local_ip) {
    uint32_t target_subnet = target_ipv4_host & 0xFFFFFF00u;
    sc_tick deadline = sc_tick_now() + SC_TICK_FROM_MS(timeout_ms);

    while (sc_tick_now() < deadline) {
        struct ifaddrs *ifaddr = NULL;
        if (getifaddrs(&ifaddr) == 0 && ifaddr) {
            bool found = false;
            uint32_t matched_ip = 0;
            for (struct ifaddrs *ifa = ifaddr; ifa != NULL; ifa = ifa->ifa_next) {
                if (!ifa->ifa_addr || ifa->ifa_addr->sa_family != AF_INET) {
                    continue;
                }
                if (wifi_ifname && wifi_ifname[0] != '\0'
                        && (!ifa->ifa_name || strcmp(ifa->ifa_name, wifi_ifname) != 0)) {
                    continue;
                }
                unsigned int flags = ifa->ifa_flags;
                if (!(flags & IFF_UP) || !(flags & IFF_RUNNING) || (flags & IFF_LOOPBACK)) {
                    continue;
                }
                const struct sockaddr_in *sin = (const struct sockaddr_in *) ifa->ifa_addr;
                uint32_t host_ip = ntohl(sin->sin_addr.s_addr);
                if ((host_ip & 0xFFFFFF00u) == target_subnet && host_ip != target_ipv4_host) {
                    matched_ip = host_ip;
                    found = true;
                    break;
                }
            }
            freeifaddrs(ifaddr);
            if (found) {
                if (out_local_ip) {
                    *out_local_ip = matched_ip;
                }
                return true;
            }
        }
        usleep(50 * 1000);
    }
    return false;
}

static CWNetwork *
pick_best_network(NSSet<CWNetwork *> *found) {
    CWNetwork *best = nil;
    for (CWNetwork *net in found) {
        if (!best) {
            best = net;
            continue;
        }
        BOOL net5 = (net.wlanChannel && net.wlanChannel.channelBand == kCWChannelBand5GHz);
        BOOL best5 = (best.wlanChannel && best.wlanChannel.channelBand == kCWChannelBand5GHz);
        if (net.rssiValue > best.rssiValue + 5) {
            best = net;
        } else if (net5 && !best5 && net.rssiValue >= best.rssiValue - 5) {
            best = net;
        }
    }
    return best;
}

static CWNetwork *
scan_for_ephemeral_ssid(CWInterface *wifi, NSString *nsSsid, NSError **outErr) {
    NSData *ssidData = [nsSsid dataUsingEncoding:NSUTF8StringEncoding];
    NSSet<CWNetwork *> *found = nil;
    if (ssidData && [wifi respondsToSelector:@selector(scanForNetworksWithSSID:includeHidden:error:)]) {
        // Directed probe scan works on macOS 14+/27.x even without Location Services.
        found = [wifi scanForNetworksWithSSID:ssidData includeHidden:YES error:outErr];
    } else if (ssidData && [wifi respondsToSelector:@selector(scanForNetworksWithSSID:error:)]) {
        found = [wifi scanForNetworksWithSSID:ssidData error:outErr];
    } else {
        found = [wifi scanForNetworksWithName:nsSsid error:outErr];
    }
    return found.count > 0 ? pick_best_network(found) : nil;
}

static const char *
p2p_band_label(uint8_t band) {
    if (band == SC_P2P_BAND_5GHZ) {
        return "5 GHz";
    }
    if (band == SC_P2P_BAND_2GHZ) {
        return "2.4 GHz";
    }
    return "auto-band";
}

bool
sc_p2p_macos_stop_remote(const uint8_t ble_key[SC_P2P_KEY_LEN],
                         const char *counter_path,
                         int timeout_ms) {
    if (timeout_ms <= 0) {
        timeout_ms = 5000;
    }
    @autoreleasepool {
        return run_ble_exchange(ble_key, SC_P2P_OPCODE_STOP_P2P, counter_path,
                                timeout_ms, NULL, NULL, NULL, NULL);
    }
}

bool
sc_p2p_macos_connect(const uint8_t ble_key[SC_P2P_KEY_LEN],
                     const char *counter_path,
                     int timeout_ms,
                     struct sc_p2p_session *out) {
    if (!ble_key || !out) {
        return false;
    }
    memset(out, 0, sizeof(*out));
    if (timeout_ms <= 0) {
        timeout_ms = SC_P2P_DEFAULT_TIMEOUT_MS;
    }

    @autoreleasepool {
        CWInterface *wifi = [CWWiFiClient sharedWiFiClient].interface;
        if (!wifi) {
            LOGE("No macOS Wi-Fi interface available for CoreWLAN P2P join");
            return false;
        }
        if (!wifi.powerOn) {
            LOGE("Mac Wi-Fi is turned off; turn on Wi-Fi to join ephemeral Wi-Fi Direct group");
            return false;
        }

        sc_tick total_start = sc_tick_now();
        struct sc_p2p_response rsp;
        struct sc_p2p_credentials creds;
        memset(&rsp, 0, sizeof(rsp));
        memset(&creds, 0, sizeof(creds));

        int64_t ble_discover_ms = 0;
        int64_t ble_gatt_ms = 0;
        if (!run_ble_exchange(ble_key, SC_P2P_OPCODE_START_P2P, counter_path,
                              timeout_ms, &rsp, &creds, &ble_discover_ms, &ble_gatt_ms)) {
            out->last_error_code = rsp.error_code;
            if (rsp.error_code == SC_P2P_ERR_HOTSPOT_ACTIVE) {
                out->ipv4 = rsp.ipv4;
                out->tls_port = rsp.tls_port;
            }
            OPENSSL_cleanse(&creds, sizeof(creds));
            return false;
        }

        LOGI("Signed BLE wake + Android GO ready in %" PRId64 " ms; joining ephemeral %s Wi-Fi Direct group...",
             ble_gatt_ms, p2p_band_label(rsp.band));

        // Let the phone's freshly formed Soft-AP emit initial beacons before spending
        // macOS's rate-limited CoreWLAN active scan slot (~10 s EBUSY cooldown on macOS 27.x).
        usleep(250 * 1000);

        sc_tick scan_start = sc_tick_now();
        sc_tick scan_deadline = scan_start + SC_TICK_FROM_MS(13500);
        CWNetwork *targetNet = nil;
        NSError *wifiErr = nil;
        @autoreleasepool {
            NSString *nsSsid = [NSString stringWithUTF8String:creds.ssid];
            while (!targetNet) {
                wifiErr = nil;
                targetNet = scan_for_ephemeral_ssid(wifi, nsSsid, &wifiErr);
                if (targetNet) {
                    break;
                }
                sc_tick now = sc_tick_now();
                if (now >= scan_deadline) {
                    break;
                }
                BOOL isBusy = (wifiErr && wifiErr.code == EBUSY);
                int64_t sleep_ms = isBusy ? 1000 : 350;
                int64_t rem_ms = SC_TICK_TO_MS(scan_deadline - now);
                if (sleep_ms > rem_ms) {
                    sleep_ms = rem_ms;
                }
                if (sleep_ms > 0) {
                    usleep((useconds_t) (sleep_ms * 1000));
                }
            }
        }
        int64_t wifi_scan_ms = SC_TICK_TO_MS(sc_tick_now() - scan_start);

        if (!targetNet) {
            OPENSSL_cleanse(&creds, sizeof(creds));
            LOGE("Could not find ephemeral Wi-Fi Direct AP via CoreWLAN after %" PRId64 " ms%s%s",
                 wifi_scan_ms,
                 wifiErr ? ": " : "",
                 wifiErr ? wifiErr.localizedDescription.UTF8String : "");
            sc_p2p_macos_stop_remote(ble_key, counter_path, 4000);
            return false;
        }

        sc_tick join_start = sc_tick_now();
        BOOL joined = NO;
        @autoreleasepool {
            NSString *nsPass = [NSString stringWithUTF8String:creds.passphrase];
            joined = [wifi associateToNetwork:targetNet password:nsPass error:&wifiErr];
        }
        OPENSSL_cleanse(&creds, sizeof(creds));
        int64_t wifi_join_ms = SC_TICK_TO_MS(sc_tick_now() - join_start);
        if (!joined) {
            LOGE("CoreWLAN failed to join Wi-Fi Direct group: %s",
                 wifiErr ? wifiErr.localizedDescription.UTF8String : "unknown");
            sc_p2p_macos_stop_remote(ble_key, counter_path, 4000);
            return false;
        }

        uint32_t targetIp = rsp.ipv4 ? rsp.ipv4 : 0xC0A83101u; // 192.168.49.1
        uint16_t targetPort = rsp.tls_port ? rsp.tls_port : 27183;
        sc_tick dhcp_start = sc_tick_now();
        uint32_t localIp = 0;
        const char *wifiIfName = wifi.interfaceName ? wifi.interfaceName.UTF8String : NULL;
        bool dhcp_ok = wait_p2p_subnet_ready(wifiIfName, targetIp, 10000, &localIp);
        int64_t dhcp_ms = SC_TICK_TO_MS(sc_tick_now() - dhcp_start);
        int64_t total_ms = SC_TICK_TO_MS(sc_tick_now() - total_start);

        if (dhcp_ok) {
            LOGI("Stage 4 P2P ready in %" PRId64 " ms (ble_discover=%" PRId64 " ms, gatt_go=%" PRId64 " ms, wifi_scan=%" PRId64 " ms, wifi_join=%" PRId64 " ms, dhcp=%" PRId64 " ms, ip=%u.%u.%u.%u)",
                 total_ms, ble_discover_ms, ble_gatt_ms, wifi_scan_ms, wifi_join_ms, dhcp_ms,
                 (localIp >> 24) & 0xFF, (localIp >> 16) & 0xFF,
                 (localIp >> 8) & 0xFF, localIp & 0xFF);
        } else {
            LOGW("DHCP subnet wait timed out after %" PRId64 " ms; attempting pinned mTLS 1.3 handshake to %u.%u.%u.%u:%u anyway",
                 dhcp_ms,
                 (targetIp >> 24) & 0xFF, (targetIp >> 16) & 0xFF,
                 (targetIp >> 8) & 0xFF, targetIp & 0xFF, (unsigned) targetPort);
        }

        out->ipv4 = targetIp;
        out->tls_port = targetPort;
        out->band = rsp.band;
        out->associated_p2p = true;
        out->ble_discover_ms = ble_discover_ms;
        out->ble_gatt_ms = ble_gatt_ms;
        out->wifi_scan_ms = wifi_scan_ms;
        out->wifi_join_ms = wifi_join_ms;
        out->dhcp_ready_ms = dhcp_ms;
        out->total_ms = total_ms;
        return true;
    }
}

static size_t
rt_roundup(size_t a) {
    return a > 0 ? (1 + ((a - 1) | (sizeof(uint32_t) - 1))) : sizeof(uint32_t);
}

bool
sc_p2p_macos_wifi_gateway_ipv4(uint32_t *out_ipv4) {
    if (!out_ipv4) {
        return false;
    }
    unsigned int wifi_idx = 0;
    @autoreleasepool {
        CWInterface *wifi = [CWWiFiClient sharedWiFiClient].interface;
        if (wifi && wifi.interfaceName) {
            wifi_idx = if_nametoindex(wifi.interfaceName.UTF8String);
        }
    }

    int mib[6] = { CTL_NET, PF_ROUTE, 0, AF_INET, NET_RT_FLAGS, RTF_GATEWAY };
    size_t needed = 0;
    if (sysctl(mib, 6, NULL, &needed, NULL, 0) != 0 || needed == 0) {
        return false;
    }
    uint8_t *buf = malloc(needed);
    if (!buf) {
        return false;
    }
    if (sysctl(mib, 6, buf, &needed, NULL, 0) != 0) {
        free(buf);
        return false;
    }

    bool found = false;
    uint32_t fallback_gw = 0;
    for (uint8_t *next = buf; next + sizeof(struct rt_msghdr) <= buf + needed; ) {
        const struct rt_msghdr *rtm = (const struct rt_msghdr *) next;
        if (rtm->rtm_msglen == 0 || next + rtm->rtm_msglen > buf + needed) {
            break;
        }
        const uint8_t *sa_ptr = next + sizeof(struct rt_msghdr);
        const uint8_t *rtm_end = next + rtm->rtm_msglen;
        const struct sockaddr_in *dst = NULL;
        const struct sockaddr_in *gw = NULL;
        const struct sockaddr_in *mask = NULL;

        for (int i = 0; i < RTAX_MAX && sa_ptr < rtm_end; ++i) {
            if (!(rtm->rtm_addrs & (1 << i))) {
                continue;
            }
            const struct sockaddr *sa = (const struct sockaddr *) sa_ptr;
            if (sa->sa_family == AF_INET && sa_ptr + sizeof(struct sockaddr_in) <= rtm_end) {
                if (i == RTAX_DST) {
                    dst = (const struct sockaddr_in *) sa;
                } else if (i == RTAX_GATEWAY) {
                    gw = (const struct sockaddr_in *) sa;
                } else if (i == RTAX_NETMASK) {
                    mask = (const struct sockaddr_in *) sa;
                }
            }
            sa_ptr += rt_roundup(sa->sa_len);
        }

        if (dst && gw && dst->sin_addr.s_addr == 0
                && (!mask || mask->sin_addr.s_addr == 0)) {
            uint32_t gw_host = ntohl(gw->sin_addr.s_addr);
            if (gw_host != 0) {
                if (wifi_idx == 0 || rtm->rtm_index == wifi_idx) {
                    *out_ipv4 = gw_host;
                    found = true;
                    break;
                }
                if (fallback_gw == 0) {
                    fallback_gw = gw_host;
                }
            }
        }
        next += rtm->rtm_msglen;
    }
    free(buf);
    if (!found && fallback_gw != 0) {
        *out_ipv4 = fallback_gw;
        found = true;
    }
    return found;
}

void
sc_p2p_macos_teardown(struct sc_p2p_session *session) {
    if (!session || !session->associated_p2p) {
        return;
    }
    session->associated_p2p = false;
    @autoreleasepool {
        CWInterface *wifi = [CWWiFiClient sharedWiFiClient].interface;
        if (wifi) {
            LOGI("Disassociating from ephemeral Wi-Fi Direct group (macOS will auto-rejoin preferred Wi-Fi)...");
            [wifi disassociate];
        }
    }
}
