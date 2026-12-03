# Termux terminal emulator

The terminal emulator (`com.termux.terminal`) and renderer (`com.termux.view`)
from [termux-app](https://github.com/termux/termux-app) at revision
`8629e632fcb95da272221be327db653fb24befe9`, under the Apache License 2.0.

Four files are modified, each marked at the top:

- `view/TerminalRenderer.java` renders a given number of rows, can show the
  primary buffer while an app uses the alternate screen, draws a hollow
  cursor in unfocused panes, and exposes where the first row starts.
- `terminal/TerminalEmulator.java` adds `getPrimaryBuffer()` and ignores the
  screen title string (`ESC k title ESC \`), which shells send inside tmux and
  tmux control mode passes on.
- `terminal/TerminalColors.java` adds `setTheme()` for per-terminal default
  colors, the 16 ANSI colors included.
- `terminal/TerminalBuffer.java` times bitmap cleanup with `System.nanoTime()`, so
  the emulator runs in plain JVM unit tests.

The other files are unchanged. BekTTY doesn't use `TerminalSession` or `JNI`,
which start local shells in Termux, but keeps them because
`TerminalSessionClient` refers to them.
