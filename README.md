# BekTTY

BekTTY is an SSH terminal for Android tablets and phones. I built it to run
coding agents such as Claude Code and Codex on remote machines from a tablet,
so it keeps sessions alive through network changes and app restarts, and shows
tmux and Rex windows and panes as native tabs and splits.

It is under active development. Download the APK from
[Releases](https://github.com/sbekti/bektty/releases), or build it from source
(see [Build](#build)).

Releases are signed with the BekTTY key. Before installing one, check that its
signing certificate has this SHA-256 fingerprint, and do not install it if the
fingerprint differs:

```sh
apksigner verify --print-certs bektty-0.30.0.apk
```

SHA-256: `d2:dc:3c:cd:17:8a:5c:68:76:3f:c8:f9:83:c9:c6:51:78:c4:62:2a:5a:30:1a:e8:b5:6f:02:16:4d:66:70:63`

To check that an APK was built from this repository by its release workflow,
run `gh attestation verify bektty-0.30.0.apk -R sbekti/bektty`.

## What it does

- Connects over SSH, optionally through a jump host, with keys generated on the
  device, pasted, or imported.
- Joins your tailnet by itself, so tailnet hosts work without the Tailscale
  app's VPN.
- Uses Eternal Terminal, if the server runs it, so a connection survives
  switching networks or sleeping the device.
- Drives tmux in control mode (`tmux -CC`), like iTerm2: each tmux window is a
  tab and each pane a split, with local scrollback and text selection.
- Shows [Rex](https://www.superlogical.com/rex) sessions the same way, over SSH,
  and resumes them after a drop without redrawing.
- Reopens tmux, Rex, and Eternal Terminal workspaces after the app restarts.
- Uploads pasted files and images for agents to read, downloads the files they
  make, and forwards server ports to the device.
- Turns agent notifications and the terminal bell into Android notifications.

## Server requirements

- An SSH server.
- tmux 3.2 or later, for tmux mode.
- Rex, for Rex mode. BekTTY runs `rex __internal dial-stdio` over SSH, so no
  Rex port has to be open.
- Eternal Terminal's `etserver`, if you turn Eternal Terminal on for a host.

BekTTY changes nothing on the server. Everything it needs, such as Eternal
Terminal's disconnect timeout, is set from the client.

## Keyboard shortcuts

Shortcuts follow Chrome where its keys don't take ones the shell needs. The
rest use Ctrl+Shift, as other terminals do, so Ctrl+T, Ctrl+W, and Ctrl+F still
reach the shell. Press Meta+/ to see them in Android's shortcut list.

| Shortcut | Action |
|---|---|
| Ctrl+Shift+T | New tab |
| Ctrl+Shift+W | Close pane, or its tab when it is the last one |
| Ctrl+Tab, Ctrl+Shift+Tab | Next tab, previous tab |
| Ctrl+Page Down, Ctrl+Page Up | Next tab, previous tab |
| Ctrl+1 to 8, Ctrl+9 | Go to a tab, go to the last tab |
| Ctrl+Shift+D, Ctrl+Shift+E | Split down, split right |
| Ctrl+Shift+Z | Zoom the pane to fill the tab, or end the zoom |
| Ctrl+Shift+[, Ctrl+Shift+] | Swap the pane with the previous pane, the next pane |
| Ctrl+Shift+Arrow | Go to the pane in that direction |
| Ctrl+Shift+C, Ctrl+Shift+V | Copy, paste |
| Ctrl+Shift+F | Find |
| Ctrl+=, Ctrl+-, Ctrl+0 | Larger, smaller, default text size |
| Ctrl+Shift+Page Up, Ctrl+Shift+Page Down | Move the tab left, right |
| F11 | Full screen, which Back also leaves |
| Ctrl+Shift+H | Show hosts |
| Shift+Enter | New line in Claude Code, Codex, and similar prompts |

Programs that turn on the [Kitty keyboard protocol](https://sw.kovidgoyal.net/kitty/keyboard-protocol/),
such as Neovim and Helix, get the keys of a hardware keyboard in it, so they
can tell Ctrl+I from Tab and Esc from Alt.

## Extra keys and shortcuts

With a touch keyboard, a row of extra keys sits above it. The bolt key on that
row opens a panel of shortcuts for Claude Code, Codex, tmux, and keys you
define yourself. Settings > Keyboard chooses which keys the row shows, and in
what order.

A custom key sends a list of steps separated by commas:

| Step | Sends |
|---|---|
| `C-b`, `M-p`, `S-Tab` | A key with Ctrl, Alt, or Shift |
| `Esc`, `Tab`, `Enter`, `Up`, `PgUp`, `F5` | A named key |
| `text:git status` | Text as it is. Write `\,` for a comma |

For example, `C-b, c` opens a tmux window, and `text:/compact, Enter` runs a
Claude Code command.

## Connections

- A host can connect through another saved host, as OpenSSH's ProxyJump does.
  It can also forward an agent, so git and ssh on the server can use the
  device's keys. Each host chooses which keys to offer and when to ask first.
- In tmux mode, a host without a session name lists the server's sessions when
  you connect.
- When another tmux client keeps a window smaller than your screen, a banner
  says so, and its Detach others button detaches the other clients so the
  window takes your size. Detach other clients in the menu does the same at
  any time.
- In Rex mode, BekTTY takes the panes of the tab it shows, so they take your
  screen's size. When another Rex client takes one back, a
  banner says so, and Take over takes it again. BekTTY never moves the active
  tab or focus that other Rex clients see.
- After a drop, Rex continues the same client for a minute, and each pane picks
  up from the last byte shown. After longer, BekTTY redraws the panes from
  Rex's copy of the screen.
- tmux, Rex, and Eternal Terminal workspaces reopen when BekTTY restarts. Eternal
  Terminal shells pick up where they were. BekTTY asks each server to end a
  session that stays disconnected longer than a set time, 24 hours by default.

## Built-in Tailscale

BekTTY can join your tailnet by itself, so you can reach tailnet hosts with the
Tailscale app's VPN off. Turn on Settings > Tailscale > Use built-in Tailscale
and sign in in your browser.

- BekTTY joins as a device of its own, separate from the Tailscale app on the
  same device. Its name is the device's name with `-bektty`, and you can
  change it.
- Your tailnet's access rules apply to it as to any of your devices. To reach
  hosts behind a subnet router, the rules must allow your user to reach those
  addresses.
- A host goes through Tailscale when the tailnet reaches its address: a
  device's Tailscale IP, or an address in a subnet route. Everything else uses
  the normal network. A host on the network the device is on stays on it, even
  when a subnet route covers it.
- Use Tailscale DNS looks up host names with your tailnet's DNS first, so
  MagicDNS names and split DNS domains work. Use full names, such as
  `server.example.com`, because search domains don't apply.
- BekTTY sends nothing to Tailscale's log servers.
- Sign out removes BekTTY from your tailnet until you sign in again.

## Files and ports

- Paste a copied file, such as an image or a PDF, and BekTTY uploads it over
  SFTP and types its path, which Claude Code and Codex can read. Images from
  the keyboard work too. Images agents can't read, such as HEIC, become PNG.
  The limit is 20 MB.
- Pasted files go to the host's upload folder, `/tmp` unless you set another,
  and only you can read them. BekTTY never deletes uploads: the system cleans
  `/tmp`, and any other folder is yours to manage.
- Upload file in the menu sends a file you pick to a path on the server, as
  `scp` does: into a folder under its own name, or as the file the path names.
  The path starts as your home folder, `~`. BekTTY asks before it replaces a
  file. When it's done, Type path types the file's path in the terminal.
- Download file in the menu saves a file from the server on this device. Type
  its path, or select it in the terminal first, as agents print the paths of
  files they make. A relative path starts in the folder of the pane you're in
  with tmux, and in your home folder otherwise. Then choose where to save it.
- Port forwarding in the menu makes a server port reachable on the device at
  `localhost`. Pick from the ports programs are listening on, or type any
  port. To reach another machine through the server, type `host:port`, such
  as `db.internal:5432`, with IPv6 addresses in brackets. BekTTY listens on loopback only and uses the same port number when it
  is free. Each host remembers its forwards and sets them up again on every
  connect, and after a dropped connection.
- Tapping an http or https link to `localhost` or `127.0.0.1` with a port, such
  as a dev server's `http://localhost:5173`, forwards that server port as above
  and opens the link. When the device uses another port number, the link opens
  with that number.

Uploads, downloads, and forwards use an SSH connection of their own.

## Links

Tap a web address to open it in your default browser. With a mouse or
touchpad, hold Ctrl to underline the link under the pointer, and Ctrl+click to
open it, even in programs that use the mouse. Long-press or right-click a link
to select all of it, with Open link and Copy. Programs can also mark text as a
link with OSC 8, as Claude Code does inside tmux 3.4 or later, so links that
wrap across lines or show a title still open. Elsewhere, `FORCE_HYPERLINK=1`
turns them on in Claude Code. Only web links open. A link to `localhost` on
the server, such as a dev server's, opens through a port forward (see Files and
ports).

## Tabs

- A faint dot on a background tab means new output. An amber dot means a
  program rang the bell or sent a notification, as agents do when they need
  you.
- Drag a tab sideways to move it, with a mouse, touchpad, or finger.
- Right-click or long-press a tab to rename or move it. With a mouse or
  touchpad, double-click a tab to rename it. With tmux, this renames and moves
  the tmux window.
- To move a pane within its tab, Ctrl+drag it onto another pane with a mouse
  or touchpad. On a touch screen, choose Move pane from the menu, then tap the
  other pane. Near an edge of the other pane, the pane moves to that side. In
  the middle, the two panes swap. With tmux, this moves the tmux pane.

## Gestures

- Drag to scroll, or swipe with two fingers on a touchpad. Dragging up at the
  newest line puts the touch keyboard away.
- Swipe sideways with two fingers to switch tabs: left for the next tab.
- Double-tap to paste, and pinch to resize text.

Settings > Terminal > Gestures can turn each of these off.

## Notifications from agents

When a terminal isn't on screen, BekTTY turns the notifications programs send
(OSC 9 and OSC 777) and the bell into Android notifications. Tapping one opens
that host. To have agents send them:

- Codex: in `~/.codex/config.toml`, set `notifications = true` and
  `notification_method = "osc9"` under `[tui]`.
- Claude Code: set `"preferredNotifChannel": "iterm2"` in its settings.

In BekTTY's tmux mode these reach the app directly. In a tmux session you start
yourself, also set `set -g allow-passthrough on`.

## Diagnostics

BekTTY keeps a local log of connection and tmux events. These include connects,
drops, reconnects, tmux commands and notifications, pane loads, and a snapshot
of the tmux client's state when it stops getting answers. Typed keys and pasted
text are left out, but the log holds host names, tmux window and session names,
and error text from the server, which can include a line the shell printed when
tmux failed to start. Review it before sharing. It stays on the device, under
2 MB.

To send it, open Settings > About > Share log. Over adb, it is in
`/sdcard/Android/data/com.bekti.bektty/files/logs/`.

## Build

You need an x86-64 Linux machine with Docker. The image in `Dockerfile` pins
the JDK, Android SDK, NDK, CMake, Go, and Zig, so the machine needs nothing else. To
install on a device you also need `adb` from Android platform-tools. BekTTY
runs on Android 12 or later, on arm64.

```sh
scripts/build-apk              # release APK, unit tests, and lint
scripts/build-apk debug        # debug APK and unit tests
scripts/deploy                 # release build, install on a device, and open
```

Builds are signed with a key in `${XDG_DATA_HOME:-~/.local/share}/bektty`.
`CREATE_SIGNING_KEY=1` creates one on the first build. Debug and release builds
share one application ID (`com.bekti.bektty`), so a device only ever has one
BekTTY. Keep the key: Android only installs an update signed with the same
key.

CI builds the release APK with a throwaway key on every push to `main` and
every pull request, and keeps it as a build artifact. Pushing a tag such as
`v0.30.0` that matches `versionName` publishes a release signed with the BekTTY
key. CI reads the key from the `SIGNING_KEY` (the base64 `signing.p12`) and
`SIGNING_PASSWORD` secrets of the `release` environment, which only `v*` tags
can use. It checks the APK's certificate against the fingerprint above and
attests where the APK was built. Releases are immutable: raise `versionName`
and `versionCode` to fix one.

## Tests

Unit tests run with every build. They cover SSH keys, the tmux control-mode
client, the Rex protocol, pane layout, the terminal and its Ghostty library,
and which hosts go through Tailscale. Connections are tested by hand on a
device against SSH, tmux, Rex, and Eternal Terminal hosts.

## Layout

| Path | Contents |
|---|---|
| `app/` | The Android app |
| `native/` | The builds of the Eternal Terminal client, Ghostty's terminal library, and the Tailscale library in `native/tailscale`, with their JNI bridges |
| `third_party/sshlib/` | sshlib's fixes, applied to its pinned release at build time, and the module that compiles it |
| `scripts/` | Build and deploy scripts |

## Acknowledgments

BekTTY's terminal emulator is [Ghostty](https://ghostty.org)'s libghostty-vt,
its SSH client is [sshlib](https://github.com/connectbot/sshlib) from ConnectBot,
and it embeds the [Eternal Terminal](https://github.com/MisterTea/EternalTerminal)
client and [Tailscale](https://github.com/tailscale/tailscale)'s tsnet. Its tmux
integration follows [iTerm2](https://github.com/gnachman/iTerm2)'s.

## License

Apache License 2.0. See `LICENSE`, and `NOTICE` for the third-party software
BekTTY includes.
