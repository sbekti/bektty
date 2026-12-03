# BekTTY

An SSH terminal for Android tablets and phones, built for long-running remote
sessions such as coding agents. It supports Eternal Terminal for connections
that survive network changes, and tmux control mode so tmux windows and panes
appear as native tabs and splits.

BekTTY is under active development and not yet released.

## Requirements

- Android 12 or newer on arm64
- An x86-64 Linux build host with Docker
- `adb` from Android platform-tools, to install on a device

## Build

The Docker image in `Dockerfile` pins the JDK, Android SDK, NDK, and CMake, so
the host needs nothing else.

```sh
scripts/build-apk              # release APK, unit tests, and lint
scripts/build-apk debug        # debug APK and unit tests
scripts/deploy                 # release build, install on a device, and open
```

Every build is signed with a key in `${XDG_DATA_HOME:-~/.local/share}/bektty`,
created on first use. Debug and release builds share one application ID
(`com.bekti.bektty`), so a device only ever has one BekTTY. Keep the key to
install updates over an existing app.

## Test

Unit tests run with every build and cover SSH keys, the tmux control-mode
client, pane layout, and the terminal emulator changes. Connections are tested
by hand on a device against SSH, tmux, and Eternal Terminal hosts.

## Layout

| Path | Contents |
|---|---|
| `app/` | The Android app |
| `termux/` | Termux terminal emulator, vendored (see its README) |
| `native/` | Eternal Terminal client build and its JNI bridge |
| `scripts/` | Build and deploy scripts |

## License

Apache License 2.0. See `LICENSE` and, for included third-party software,
`NOTICE`.
