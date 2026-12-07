# Termux terminal emulator

The terminal emulator (`com.termux.terminal`) and renderer (`com.termux.view`)
from [termux-app](https://github.com/termux/termux-app) at revision
`8629e632fcb95da272221be327db653fb24befe9`, under the Apache License 2.0.

Six files are modified, each marked at the top:

- `view/TerminalRenderer.java` renders a given number of rows, can show the
  primary buffer while an app uses the alternate screen, draws a hollow
  cursor in unfocused panes, exposes where the first row starts, and
  highlights given cells in black on yellow, as for find matches.
- `terminal/TerminalEmulator.java` adds `getPrimaryBuffer()`, ignores the
  screen title string (`ESC k title ESC \`), which shells send inside tmux and
  tmux control mode passes on, passes on OSC 9 and OSC 777 notifications,
  sends focus events to programs that ask for them (DECSET 1004), has a
  default cursor style that `CSI 0 q` returns to, records OSC 8
  hyperlinks on the characters they cover, and reports synchronized output
  (DECSET 2026) for the view to hold frames back.
- `terminal/TerminalRow.java` keeps each cell's OSC 8 hyperlink, only in rows
  that have one.
- `terminal/TerminalOutput.java` adds `onNotification()` for those notifications.
- `terminal/TerminalColors.java` adds `setTheme()` for per-terminal default
  colors, the 16 ANSI colors included.
- `terminal/TerminalBuffer.java` times bitmap cleanup with `System.nanoTime()`, so
  the emulator runs in plain JVM unit tests, keeps hyperlinks when lines
  reflow on resize, and crops the alternate screen on resize instead of
  reflowing it, as tmux does.

The other files are unchanged. BekTTY doesn't use `TerminalSession` or `JNI`,
which start local shells in Termux, but keeps them because
`TerminalSessionClient` refers to them.
