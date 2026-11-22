#ifndef SC_TLS_AUTH_MACOS_H
#define SC_TLS_AUTH_MACOS_H

#include "common.h"

#include <stdbool.h>
#include <stddef.h>

struct sc_controller;

/**
 * Require macOS Touch ID (falling back to macOS device owner password if
 * biometrics are unavailable, e.g. clamshell mode) once per mirror session.
 *
 * After successful authentication, if keychain_service and keychain_account are
 * non-NULL, looks up the encrypted client key passphrase in the macOS Keychain
 * and writes it to out_passphrase. Sets *has_passphrase = true if found.
 *
 * Returns true if authentication succeeded, false if cancelled/denied/failed.
 */
bool
sc_tls_macos_authenticate_session(const char *reason,
                                  const char *keychain_service,
                                  const char *keychain_account,
                                  char *out_passphrase,
                                  size_t out_cap,
                                  bool *has_passphrase);

/**
 * Looks up the phone unlock PIN securely stored in macOS Keychain under
 * service "scrcpy-device-pin" (account "default") after authenticating with Touch ID.
 */
bool
sc_tls_macos_lookup_device_pin(char *out_pin, size_t out_cap, bool *has_pin);

/**
 * Asynchronously triggers Touch ID and unlocks the device if authenticated.
 * Wakes the screen, shows the PIN bouncer (AKEYCODE_MENU), types the PIN digits,
 * and presses AKEYCODE_ENTER.
 */
void
sc_tls_macos_unlock_device_async(struct sc_controller *controller);

#endif
