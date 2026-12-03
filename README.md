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

Unit tests run with every build. Connection tests run on an emulator against a
disposable host with OpenSSH, tmux, and Eternal Terminal:

```sh
export BEKTTY_TEST_PASSWORD=...   # any throwaway value
test/run-fixture
scripts/emulator start
scripts/build-apk debug x86_64
scripts/gradle-docker -Pabi=x86_64 :app:assembleDebugAndroidTest
scripts/emulator adb install -r /project/app/build/outputs/apk/debug/app-debug.apk
scripts/emulator adb install -r /project/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
test/emulator-fixture ssh
test/emulator-fixture et
python3 test/et-link-test.py      # ET survives a dropped connection
```

## Layout

| Path | Contents |
|---|---|
| `app/` | The Android app |
| `termux/` | Termux terminal emulator, vendored (see its README) |
| `native/` | Eternal Terminal client build and its JNI bridge |
| `scripts/` | Build, deploy, and emulator scripts |
| `test/` | Test host and emulator connection tests |

## License

Apache License 2.0. See `LICENSE` and, for included third-party software,
`NOTICE`.
