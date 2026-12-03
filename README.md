# Terminal for Android

A remote terminal for Android tablets with SSH, Eternal Terminal, and native
tmux control mode. The release application ID is `com.bekti.terminal`.

## Build

Use Docker on an x86-64 Linux build host. The image contains the JDK, Android SDK,
NDK, and CMake. The build caches and SDK image are local to this project.

```sh
scripts/build-apk debug
scripts/build-apk release
scripts/sign-apk
```

The debug APK is under `app/build/outputs/apk/debug/`. The signed release is
`build/releases/terminal.apk`. Preserve the signing key and its password under
`${XDG_DATA_HOME:-$HOME/.local/share}/android-terminal` to issue future updates.
Debug builds have the separate application ID `com.bekti.terminal.debug`.

For the Android emulator on an x86-64 host with KVM, use
`scripts/emulator start`. Build the x86-64 native client with
`scripts/build-apk emulator` if the emulator does not support ARM64 translation.
Use `scripts/emulator adb` to issue commands to this emulator.

## Connect

Terminal opens to **Hosts**. Use **Add host** to save an SSH destination, then tap
its row to connect. The row menu offers **Edit**, **Delete**, and **Disconnect**
for a live connection. Android Back returns to the host list while the session
continues to run.

New hosts open a plain shell by default. Turn on **tmux integration** to use a
named remote workspace. The terminal’s X detaches tmux and leaves its work
running. For a plain shell, X asks before closing the tab. Turn on **Eternal
Terminal** separately if the server runs Eternal Terminal 7.1.1 and its TCP port
is reachable.

Use **Ctrl+Shift+T** for a new tab, **Ctrl+Shift+D** to split right,
**Ctrl+Shift+E** to split down, and **Ctrl+Shift+1** through **Ctrl+Shift+9** to
select a tab by position. Drag tabs to reorder them, or hold a
tab before dragging by touch. Reordering windows within a tmux session updates
their order on the server. Use a tab’s close button to close it, or choose
**Close pane** in the terminal menu to close the focused split. Customize or
reset bindings under **Settings >
Keyboard & clipboard**. When a split gets too narrow, use **Panes** to switch.

Assign an SSH key or save a password from the host editor. **Settings > SSH
Keys** manages reusable keys imported from a file or the clipboard. Verify a
new SSH fingerprint independently before trusting it.

Touch and hold a word to select it, then use the handles and Android’s Copy
and Paste toolbar. With a keyboard, use **Ctrl+Shift+C** and **Ctrl+Shift+V**.

## Emulator connection checks

Start the disposable host with `test/run-fixture` after setting
`TERMINAL_TEST_PASSWORD` to a disposable value. Its SSH and ET ports bind to
the devserver loopback. Start the emulator and build the debug test APK with
`scripts/gradle-docker :app:assembleDebugAndroidTest`. Install the debug and
test APKs on the emulator, then run `test/emulator-fixture ssh` and
`test/emulator-fixture et`. The checks exercise shell input and output,
splitting a pane, detaching, and restoring pane history on reattach.
To check ET recovery from an interrupted connection, run
`python3 test/et-link-test.py` with the same emulator and host running.
