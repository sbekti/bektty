# BekTTY

A remote terminal for Android tablets and phones with SSH, Eternal Terminal, and
native tmux control mode. The application ID is `com.bekti.bektty`.

## Build and deploy

Use Docker on an x86-64 Linux build host. The image contains the JDK, Android SDK,
NDK, and CMake.

```sh
scripts/build-apk            # signed release APK for arm64
scripts/build-apk debug      # signed debug APK
scripts/deploy               # build, install on the tablet, and open
```

Every build is signed with the key in
`${XDG_DATA_HOME:-$HOME/.local/share}/bektty`, created on first use. Debug and
release builds share one application ID, so the device only ever has one
BekTTY. `scripts/deploy` also removes any other `com.bekti.*` package, such as earlier names.
Keep the key to install updates over an existing app.

For the Android emulator on an x86-64 host with KVM, use `scripts/emulator start`
and `scripts/build-apk debug x86_64`.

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
