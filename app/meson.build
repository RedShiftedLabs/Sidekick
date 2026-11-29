src = [
    'src/main.c',
    'src/adb/adb.c',
    'src/adb/adb_device.c',
    'src/adb/adb_parser.c',
    'src/adb/adb_tunnel.c',
    'src/audio_player.c',
    'src/audio_regulator.c',
    'src/cli.c',
    'src/clock.c',
    'src/compat.c',
    'src/control_msg.c',
    'src/controller.c',
    'src/decoder.c',
    'src/demuxer.c',
    'src/device_msg.c',
    'src/disconnect.c',
    'src/egl.c',
    'src/events.c',
    'src/file_pusher.c',
    'src/fps_counter.c',
    'src/frame_buffer.c',
    'src/hwdec.c',
    'src/icon.c',
    'src/input_manager.c',
    'src/keyboard_sdk.c',
    'src/mouse_capture.c',
    'src/mouse_sdk.c',
    'src/opengl.c',
    'src/options.c',
    'src/packet_merger.c',
    'src/receiver.c',
    'src/recorder.c',
    'src/scrcpy.c',
    'src/screen.c',
    'src/sdl_hints.c',
    'src/server.c',
    'src/texture.c',
    'src/version.c',
    'src/video_regulator.c',
    'src/hid/hid_gamepad.c',
    'src/hid/hid_keyboard.c',
    'src/hid/hid_mouse.c',
    'src/interop/interop.c',
    'src/interop/interop_software.c',
    'src/trait/frame_source.c',
    'src/trait/packet_source.c',
    'src/uhid/gamepad_uhid.c',
    'src/uhid/keyboard_uhid.c',
    'src/uhid/mouse_uhid.c',
    'src/uhid/uhid_output.c',
    'src/util/acksync.c',
    'src/util/audiobuf.c',
    'src/util/average.c',
    'src/util/env.c',
    'src/util/file.c',
    'src/util/intmap.c',
    'src/util/intr.c',
    'src/util/log.c',
    'src/util/memory.c',
    'src/util/net.c',
    'src/util/net_intr.c',
    'src/util/p2p_crypto.c',
    'src/util/process.c',
    'src/util/process_intr.c',
    'src/util/rand.c',
    'src/util/sdl.c',
    'src/util/strbuf.c',
    'src/util/str.c',
    'src/util/term.c',
    'src/util/thread.c',
    'src/util/tick.c',
    'src/util/timeout.c',
    'src/util/tls.c',
    'src/util/handover_proxy.c',
    'src/macos/auth/tls_auth_macos.m',
    'src/macos/net/mdns_macos.c',
    'src/macos/net/p2p_macos.m',
    'src/macos/ui/ui_trackpad_gestures.m',
    'src/macos/ui/ui_phone_files.m',
    'src/macos/ui/ui_hud.m',
    'src/macos/ui/ui_internal.m',
    'src/macos/ui/ui_macos.m',
    'src/macos/ui/ui_menu.m',
    'src/macos/ui/ui_status_item.m',
    'src/macos/ui/ui_toolbar.m',
    'src/macos/ui/ui_display_view.m',
    'src/macos/ui/ui_input_bridge.m',
    'src/macos/ui/ui_spring.m',
    'src/macos/ui/ui_window_effects.m',
    'src/macos/ui/ui_haptics.m',
    'src/macos/ui/ui_app_launcher.m',
    'src/macos/ui/ui_ipc_bridge.m',
]

feature_test_macros = [
    '-D_GNU_SOURCE',
    '-D_POSIX_C_SOURCE=200809L',
    '-D_XOPEN_SOURCE=700',
    '-D_DARWIN_C_SOURCE',
]

src += [
    'src/sys/unix/file.c',
    'src/sys/unix/process.c',
]

conf = configuration_data()

add_project_arguments(feature_test_macros, language: 'c')
add_project_arguments(['-fobjc-arc', '-fno-objc-msgsend-selector-stubs'], language: 'objc')

videotoolbox_support = get_option('videotoolbox')
if videotoolbox_support
    src += [ 'src/interop/interop_videotoolbox.c' ]
endif

usb_support = get_option('usb')
if usb_support
    src += [
        'src/usb/aoa_hid.c',
        'src/usb/gamepad_aoa.c',
        'src/usb/keyboard_aoa.c',
        'src/usb/mouse_aoa.c',
        'src/usb/scrcpy_otg.c',
        'src/usb/usb.c',
    ]
endif

cc = meson.get_compiler('c')

static = get_option('static')

libdatachannel_inc = include_directories('../deps/libdatachannel/include')
libdatachannel_dir = meson.current_source_dir() + '/../deps/libdatachannel/lib'

datachannel_dep = declare_dependency(
    include_directories: libdatachannel_inc,
    link_args: [
        '-L' + libdatachannel_dir,
        '-ldatachannel',
        '-ljuice',
        '-lusrsctp',
        '-lc++',
    ]
)

dependencies = [
    dependency('libavformat', version: '>= 60.3', static: static),
    dependency('libavcodec', version: '>= 60.3', static: static),
    dependency('libavutil', version: '>= 58.2', static: static),
    dependency('libswresample', static: static),
    dependency('sdl3', version: '>= 3.2.0', static: static),
    dependency('openssl', static: static),
    dependency('appleframeworks', modules: ['AppKit', 'AVFoundation', 'CoreBluetooth', 'CoreMedia', 'CoreVideo', 'CoreWLAN', 'Foundation', 'LocalAuthentication', 'QuartzCore', 'Security', 'UniformTypeIdentifiers']),
    cc.find_library('objc'),
    datachannel_dep,
]

if usb_support
    dependencies += dependency('libusb-1.0', static: static)
endif

check_functions = [
    'strdup',
    'asprintf',
    'vasprintf',
    'nrand48',
    'jrand48',
    'reallocarray',
]

foreach f : check_functions
  if cc.has_function(f)
    define = 'HAVE_' + f.underscorify().to_upper()
    conf.set(define, true)
  endif
endforeach

conf.set('HAVE_SOCK_CLOEXEC', cc.has_header_symbol('sys/socket.h', 'SOCK_CLOEXEC'))

# the version, updated on release
conf.set_quoted('SCRCPY_VERSION', meson.project_version())

# the prefix used during configuration (meson --prefix=PREFIX)
conf.set_quoted('PREFIX', get_option('prefix'))

# build a "portable" version (with scrcpy-server accessible from the same
# directory as the executable)
conf.set('PORTABLE', get_option('portable'))

# the default client TCP port range for the "adb reverse" tunnel
# overridden by option --port
conf.set('DEFAULT_LOCAL_PORT_RANGE_FIRST', '27183')
conf.set('DEFAULT_LOCAL_PORT_RANGE_LAST', '27199')

# run a server debugger and wait for a client to be attached
conf.set('SERVER_DEBUGGER', get_option('server_debugger'))

# enable VideoToolbox hardware decoding (macOS only)
conf.set('HAVE_VIDEOTOOLBOX', videotoolbox_support)

# enable HID over AOA support
conf.set('HAVE_USB', usb_support)

configure_file(configuration: conf, output: 'config.h')

src_dir = include_directories('src')

executable('scrcpy', src,
           dependencies: dependencies,
           include_directories: src_dir,
           install: true,
           c_args: [],
           objc_args: ['-fobjc-arc', '-mmacosx-version-min=12.0'])

# <https://mesonbuild.com/Builtin-options.html#directories>
datadir = get_option('datadir') # by default 'share'

install_man('scrcpy.1')

### TESTS

# do not build tests in release (assertions would not be executed at all)
if get_option('buildtype') == 'debug'
    tests = [
        ['test_adb_parser', [
            'tests/test_adb_parser.c',
            'src/adb/adb_device.c',
            'src/adb/adb_parser.c',
            'src/util/str.c',
            'src/util/strbuf.c',
        ]],
        ['test_binary', [
            'tests/test_binary.c',
        ]],
        ['test_audiobuf', [
            'tests/test_audiobuf.c',
            'src/util/audiobuf.c',
            'src/util/memory.c',
        ]],
        ['test_cli', [
            'tests/test_cli.c',
            'src/cli.c',
            'src/options.c',
            'src/util/log.c',
            'src/util/net.c',
            'src/util/str.c',
            'src/util/strbuf.c',
            'src/util/term.c',
            'src/util/tls.c',
        ]],
        ['test_tls', [
            'tests/test_tls.c',
            'src/util/log.c',
            'src/util/net.c',
            'src/util/tls.c',
        ]],
        ['test_mdns', [
            'tests/test_mdns.c',
            'src/util/log.c',
            'src/macos/net/mdns_macos.c',
        ]],
        ['test_p2p', [
            'tests/test_p2p.c',
            'src/util/log.c',
            'src/util/p2p_crypto.c',
            'src/util/tls.c',
        ]],
        ['test_demuxer', [
            'tests/test_demuxer.c',
            'src/demuxer.c',
            'src/packet_merger.c',
            'src/trait/packet_source.c',
            'src/util/log.c',
            'src/util/net.c',
            'src/util/thread.c',
            'src/util/tick.c',
            'src/util/tls.c',
        ]],
        ['test_control_msg_serialize', [
            'tests/test_control_msg_serialize.c',
            'src/control_msg.c',
            'src/util/str.c',
            'src/util/strbuf.c',
        ]],
        ['test_device_msg_deserialize', [
            'tests/test_device_msg_deserialize.c',
            'src/device_msg.c',
        ]],
        ['test_orientation', [
            'tests/test_orientation.c',
            'src/options.c',
        ]],
        ['test_strbuf', [
            'tests/test_strbuf.c',
            'src/util/strbuf.c',
        ]],
        ['test_str', [
            'tests/test_str.c',
            'src/util/str.c',
            'src/util/strbuf.c',
        ]],
        ['test_vecdeque', [
            'tests/test_vecdeque.c',
            'src/util/memory.c',
        ]],
        ['test_vector', [
            'tests/test_vector.c',
        ]],
        ['test_handover', [
            'tests/test_handover.c',
            'src/util/handover_proxy.c',
            'src/util/log.c',
            'src/util/net.c',
            'src/util/net_intr.c',
            'src/util/thread.c',
            'src/util/tick.c',
            'src/util/tls.c',
            'src/util/intr.c',
            'src/util/process.c',
            'src/sys/unix/process.c',
            'src/macos/ui/ui_trackpad_gestures.m',
            'src/macos/ui/ui_phone_files.m',
            'src/macos/ui/ui_hud.m',
            'src/macos/ui/ui_internal.m',
            'src/macos/ui/ui_macos.m',
            'src/macos/ui/ui_menu.m',
            'src/macos/ui/ui_status_item.m',
            'src/macos/ui/ui_toolbar.m',
            'src/macos/ui/ui_display_view.m',
            'src/macos/ui/ui_input_bridge.m',
            'src/macos/ui/ui_spring.m',
            'src/macos/ui/ui_window_effects.m',
            'src/macos/ui/ui_haptics.m',
            'src/macos/ui/ui_app_launcher.m',
            'src/macos/ui/ui_ipc_bridge.m',
            'src/macos/net/p2p_macos.m',
            'src/util/p2p_crypto.c',
            'src/macos/auth/tls_auth_macos.m',
            'src/control_msg.c',
            'src/demuxer.c',
            'src/packet_merger.c',
            'src/trait/packet_source.c',
            'src/util/str.c',
            'src/util/strbuf.c',
        ]],
        ['test_ui_macos', [
            'tests/test_ui_macos.m',
            'src/util/log.c',
            'src/util/tick.c',
            'src/util/str.c',
            'src/util/strbuf.c',
            'src/control_msg.c',
            'src/macos/ui/ui_trackpad_gestures.m',
            'src/macos/ui/ui_phone_files.m',
            'src/macos/ui/ui_hud.m',
            'src/macos/ui/ui_internal.m',
            'src/macos/ui/ui_macos.m',
            'src/macos/ui/ui_menu.m',
            'src/macos/ui/ui_status_item.m',
            'src/macos/ui/ui_toolbar.m',
            'src/macos/ui/ui_display_view.m',
            'src/macos/ui/ui_input_bridge.m',
            'src/macos/ui/ui_spring.m',
            'src/macos/ui/ui_window_effects.m',
            'src/macos/ui/ui_haptics.m',
            'src/macos/ui/ui_app_launcher.m',
            'src/macos/ui/ui_ipc_bridge.m',
            'src/macos/auth/tls_auth_macos.m',
            'src/macos/net/p2p_macos.m',
            'src/util/p2p_crypto.c',
            'src/util/tls.c',
            'src/util/net.c',
        ]],
    ]

    foreach t : tests
        sources = t[1] + ['src/compat.c']
        exe = executable(t[0], sources,
                         include_directories: src_dir,
                         dependencies: dependencies,
                         c_args: ['-DSC_TEST'],
                         objc_args: ['-fobjc-arc', '-mmacosx-version-min=12.0'])
        test(t[0], exe)
    endforeach
endif

if meson.version().version_compare('>= 0.58.0')
       devenv = environment()
       devenv.set('SCRCPY_ICON_DIR', meson.current_source_dir() / 'data')
       meson.add_devenv(devenv)
endif
