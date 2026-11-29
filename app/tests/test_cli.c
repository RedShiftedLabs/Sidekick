#include "common.h"

#include <assert.h>
#include <string.h>

#include "cli.h"
#include "options.h"

static void test_flag_version(void) {
    struct scrcpy_cli_args args = {
        .opts = scrcpy_options_default,
        .help = false,
        .version = false,
    };

    char *argv[] = {"scrcpy", "-v"};

    bool ok = scrcpy_parse_args(&args, 2, argv);
    assert(ok);
    assert(!args.help);
    assert(args.version);
}

static void test_flag_help(void) {
    struct scrcpy_cli_args args = {
        .opts = scrcpy_options_default,
        .help = false,
        .version = false,
    };

    char *argv[] = {"scrcpy", "-v"};

    bool ok = scrcpy_parse_args(&args, 2, argv);
    assert(ok);
    assert(!args.help);
    assert(args.version);
}

static void test_options(void) {
    struct scrcpy_cli_args args = {
        .opts = scrcpy_options_default,
        .help = false,
        .version = false,
    };

    char *argv[] = {
        "scrcpy",
        "--always-on-top",
        "--video-bit-rate", "5M",
        "--crop", "100:200:300:400",
        "--fullscreen",
        "--max-fps", "30",
        "--max-size", "1024",
        // "--no-control" is not compatible with "--turn-screen-off"
        // "--no-playback" is not compatible with "--fulscreen"
        "--port", "1234:1236",
        "--push-target", "/sdcard/Movies",
        "--record", "file",
        "--record-format", "mkv",
        "--serial", "0123456789abcdef",
        "--show-touches",
        "--turn-screen-off",
        "--prefer-text",
        "--window-title", "my device",
        "--window-x", "100",
        "--window-y", "-1",
        "--window-width", "600",
        "--window-height", "0",
        "--window-borderless",
    };

    bool ok = scrcpy_parse_args(&args, ARRAY_LEN(argv), argv);
    assert(ok);

    const struct scrcpy_options *opts = &args.opts;
    assert(opts->always_on_top);
    assert(opts->video_bit_rate == 5000000);
    assert(!strcmp(opts->crop, "100:200:300:400"));
    assert(opts->fullscreen);
    assert(!strcmp(opts->max_fps, "30"));
    assert(opts->max_size == 1024);
    assert(opts->port_range.first == 1234);
    assert(opts->port_range.last == 1236);
    assert(!strcmp(opts->push_target, "/sdcard/Movies"));
    assert(!strcmp(opts->record_filename, "file"));
    assert(opts->record_format == SC_RECORD_FORMAT_MKV);
    assert(!strcmp(opts->serial, "0123456789abcdef"));
    assert(opts->show_touches);
    assert(opts->turn_screen_off);
    assert(opts->key_inject_mode == SC_KEY_INJECT_MODE_TEXT);
    assert(!strcmp(opts->window_title, "my device"));
    assert(opts->window_x == 100);
    assert(opts->window_y == -1);
    assert(opts->window_width == 600);
    assert(opts->window_height == 0);
    assert(opts->window_borderless);
}

static void test_options2(void) {
    struct scrcpy_cli_args args = {
        .opts = scrcpy_options_default,
        .help = false,
        .version = false,
    };

    char *argv[] = {
        "scrcpy",
        "--no-control",
        "--no-playback",
        "--record", "file.mp4", // cannot enable --no-playback without recording
    };

    bool ok = scrcpy_parse_args(&args, ARRAY_LEN(argv), argv);
    assert(ok);

    const struct scrcpy_options *opts = &args.opts;
    assert(!opts->control);
    assert(!opts->video_playback);
    assert(!opts->audio_playback);
    assert(!strcmp(opts->record_filename, "file.mp4"));
    assert(opts->record_format == SC_RECORD_FORMAT_MP4);
}

static void test_parse_shortcut_mods(void) {
    uint8_t mods;
    bool ok;

    ok = sc_parse_shortcut_mods("lctrl", &mods);
    assert(ok);
    assert(mods == SC_SHORTCUT_MOD_LCTRL);

    ok = sc_parse_shortcut_mods("rctrl,lalt", &mods);
    assert(ok);
    assert(mods == (SC_SHORTCUT_MOD_RCTRL | SC_SHORTCUT_MOD_LALT));

    ok = sc_parse_shortcut_mods("lsuper,rsuper,lctrl", &mods);
    assert(ok);
    assert(mods == (SC_SHORTCUT_MOD_LSUPER
                  | SC_SHORTCUT_MOD_RSUPER
                  | SC_SHORTCUT_MOD_LCTRL));

    ok = sc_parse_shortcut_mods("", &mods);
    assert(!ok);

    ok = sc_parse_shortcut_mods("lctrl+", &mods);
    assert(!ok);

    ok = sc_parse_shortcut_mods("lctrl,", &mods);
    assert(!ok);
}

static void test_tls_options(void) {
    // 1. Bare --tls (uses ~/.config/scrcpy-tls/config defaults)
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls"};
        assert(scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
        assert(args.opts.tls);
        assert(args.opts.tls_dst == NULL);
    }

    // 2. Explicit --tls=host:port with --tls-pin/--tls-cert/--tls-key
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {
            "scrcpy",
            "--tls=192.168.1.50:27183",
            "--tls-pin", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "--tls-cert", "/tmp/c.crt",
            "--tls-key", "/tmp/c.key",
        };
        assert(scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
        assert(args.opts.tls);
        assert(!strcmp(args.opts.tls_dst, "192.168.1.50:27183"));
        assert(!strcmp(args.opts.tls_cert, "/tmp/c.crt"));
        assert(!strcmp(args.opts.tls_key, "/tmp/c.key"));
    }

    // 3. --tls-pin without --tls must fail
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls-pin", "abcd"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }

    // 4. --tls combined with --tcpip (even without =addr) must fail
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls", "--tcpip"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }

    // 5. --tls combined with -s/--serial must fail
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls", "-s", "33161JEGR13964"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }

    // 6. --tls combined with --list-encoders must fail
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls", "--list-encoders"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }

    // 7. --tls-mdns works with --tls and fails without --tls
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls", "--tls-mdns", "s-0123456789abcdef"};
        assert(scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
        assert(args.opts.tls);
        assert(!strcmp(args.opts.tls_mdns, "s-0123456789abcdef"));
    }
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls-mdns", "s-0123456789abcdef"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }

    // 8. --tls-p2p implies --tls and rejects conflicting selectors/hosts/mDNS
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls-p2p"};
        assert(scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
        assert(args.opts.tls);
        assert(args.opts.tls_p2p);
    }
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls-p2p", "--tls=192.168.1.50:27183"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls-p2p", "--tls-mdns", "s-0123456789abcdef"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--tls-p2p", "-s", "33161JEGR13964"};
        assert(!scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
    }

    // 9. --no-turn-screen-off clears turn_screen_off
    {
        struct scrcpy_cli_args args = { .opts = scrcpy_options_default };
        char *argv[] = {"scrcpy", "--select-usb", "--new-display", "--no-turn-screen-off"};
        assert(scrcpy_parse_args(&args, ARRAY_LEN(argv), argv));
        assert(args.opts.select_usb);
        assert(args.opts.new_display != NULL);
        assert(!args.opts.turn_screen_off);
    }
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    test_flag_version();
    test_flag_help();
    test_options();
    test_options2();
    test_parse_shortcut_mods();
    test_tls_options();
    return 0;
}
