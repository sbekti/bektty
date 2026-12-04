# BekTTY

An SSH terminal for Android tablets and phones, built for long-running remote
sessions such as coding agents. It supports Eternal Terminal for connections
that survive network changes, and tmux control mode so tmux windows and panes
appear as native tabs and splits.

BekTTY is under active development and not yet released.

## Keyboard shortcuts

Shortcuts follow Chrome where its keys don't take ones the shell needs. The
rest use Ctrl+Shift, as in other terminals, so Ctrl+T, Ctrl+W, and Ctrl+F
still reach the shell. Android lists them when you press Meta+/.

| Shortcut | Action |
|---|---|
| Ctrl+Shift+T | New tab |
| Ctrl+Shift+W | Close pane, or its tab when it is the last one |
| Ctrl+Tab, Ctrl+Shift+Tab | Next tab, previous tab |
| Ctrl+Page Down, Ctrl+Page Up | Next tab, previous tab |
| Ctrl+1 to 8, Ctrl+9 | Go to a tab, go to the last tab |
| Ctrl+Shift+D, Ctrl+Shift+E | Split down, split right |
| Ctrl+Shift+Arrow | Go to the pane in that direction |
| Ctrl+Shift+C, Ctrl+Shift+V | Copy, paste |
| Ctrl+Shift+F | Find |
| Ctrl+=, Ctrl+-, Ctrl+0 | Larger, smaller, default text size |
| Ctrl+Shift+Page Up, Ctrl+Shift+Page Down | Move the tab left, right |
| F11 | Full screen, which Back also leaves |
| Ctrl+Shift+H | Show hosts |
| Shift+Enter | New line in Claude Code, Codex, and similar prompts |

## Extra keys and shortcuts

On touch keyboards, a row of extra keys sits above the keyboard. Its bolt key
opens a panel of shortcuts for Claude Code, Codex, tmux, and your own custom
keys. Settings, Keyboard chooses the keys on the row and their order.

Custom keys send keys and text as steps separated by commas:

| Step | Sends |
|---|---|
| `C-b`, `M-p`, `S-Tab` | A key with Ctrl, Alt, or Shift |
| `Esc`, `Tab`, `Enter`, `Up`, `PgUp`, `F5` | A named key |
| `text:git status` | Text as it is. Write `\,` for a comma |

For example, `C-b, c` opens a tmux window, and `text:/compact, Enter` runs
a Claude Code command.

## Connections

- A host can connect through another saved host, as OpenSSH's ProxyJump does,
  and forward an agent so git and ssh on it can use the device's keys. Each
  host chooses which keys to offer and when to ask.
- With tmux and no session name, connecting lists the host's sessions.
- When another tmux client keeps a window smaller than this screen, as iTerm2
  does with the size of its tabs, a banner offers to take over: BekTTY
  detaches the other clients and the window takes its size.
- tmux and Eternal Terminal workspaces reopen when BekTTY restarts. Eternal
  Terminal shells resume where they were, and BekTTY asks each server to end a
  session left disconnected for longer than a set time, 24 hours by default.
  Both are set by the client, so servers need no changes.

## Files and ports

- Paste a copied file, such as an image or a PDF, or an image from the
  keyboard or Paste image in the menu. BekTTY uploads it over SFTP to the
  host's upload folder, `/tmp` unless you set another, readable only by you,
  and types its path, which Claude Code and Codex can read. Images they can't
  read, such as HEIC, become PNG. Files up to 20 MB. BekTTY never deletes
  uploads: the system cleans `/tmp`, and other folders are yours to manage.
- Port forwarding in the menu forwards server ports to this device, where
  apps reach them at `localhost`. Pick from the ports programs listen on, or
  type any port. Each host remembers its forwards and sets them up on every
  connect. BekTTY listens on loopback only, uses the same port number when
  it's free, and forwards again after the connection drops.

Both use their own SSH connection and change nothing on the server.

## Links

Tap a web address to open it in your default browser. Programs can also mark
text as a link with OSC 8, as Claude Code does inside tmux 3.4 or later, so
links that wrap onto several lines or show a title still open. Elsewhere,
`FORCE_HYPERLINK=1` turns them on in Claude Code. Only web links open.

## Tabs

- A faint dot on a tab in the background means new output. An amber dot means
  a program rang the bell or sent a notification, as coding agents do when
  they need you.
- Drag a tab sideways to move it, with a mouse, touchpad, or finger.
- Right-click or long-press a tab to rename or move it. With tmux, this
  renames and moves the tmux window.

## Gestures

- Drag to scroll, or swipe with two fingers on a touchpad. Dragging up at the
  newest line puts the touch keyboard away.
- Swipe sideways with two fingers to switch tabs: left for the next tab.
- Double-tap to paste, and pinch to resize text.

Each gesture has a switch under Settings, Terminal, Gestures.

## Notifications from agents

When a terminal isn't on screen, BekTTY turns notifications that programs send
(OSC 9 and OSC 777) and the bell into Android notifications. Tapping one opens
that host. To have agents send them:

- Codex: in `~/.codex/config.toml`, set `notifications = true` and
  `notification_method = "osc9"` under `[tui]`.
- Claude Code: set `"preferredNotifChannel": "iterm2"` in its settings.

With BekTTY's tmux mode, these reach BekTTY directly. In tmux you start
yourself, also set `set -g allow-passthrough on`.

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
