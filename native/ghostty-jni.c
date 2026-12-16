// BekTTY's JNI layer over libghostty-vt: one terminal per com.bekti.bektty.terminal.Ghostty.
// It only moves data between Kotlin and the library. Every call for one terminal comes from
// one thread, which also receives the terminal's callbacks.
#include <ghostty/vt.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// Reported to programs that ask for the cell size in pixels. Few do.
#define CELL_WIDTH_PX 8
#define CELL_HEIGHT_PX 16

// The frame layout, in 32-bit ints, which Ghostty.kt reads.
#define HEADER_INTS 8
#define CELL_INTS 5

// Bits of a cell's attributes after the 11 bits of GhosttyStyleFlags.
#define ATTR_WIDE_SHIFT 11
#define ATTR_UNDERLINE_COLOR (1 << 13)
#define ATTR_GRAPHEMES (1 << 14)

// Bits of the modes nativeState reports.
#define MODE_MOUSE (1 << 0)
#define MODE_ALTERNATE (1 << 1)
#define MODE_FOCUS (1 << 2)

typedef struct {
  GhosttyTerminal terminal;
  GhosttyRenderState render;
  GhosttyRenderStateRowIterator rows;
  GhosttyRenderStateRowCells cells;
  GhosttyKeyEncoder keys;
  GhosttyKeyEvent key;
  GhosttyMouseEncoder mouse;
  GhosttyMouseEvent click;
  // The top row of the screen before a write, to count the rows the write scrolled into history.
  GhosttyTrackedGridRef top;
  // The Kotlin Ghostty, and the JNIEnv of the call in progress, for the callbacks.
  jobject owner;
  JNIEnv *env;
  // The buffer nativeFrame last filled, and how many ints it used, for a screen that hasn't changed.
  int32_t *frame;
  jint frameInts;
} Term;

static jmethodID onReply, onBell, onTitle, onCopy, onNotify, onHold;

static Term *term(jlong handle) { return (Term *)(intptr_t)handle; }

static jbyteArray bytes(JNIEnv *env, const uint8_t *data, size_t len) {
  jbyteArray array = (*env)->NewByteArray(env, (jsize)len);
  if (array && len) (*env)->SetByteArrayRegion(env, array, 0, (jsize)len, (const jbyte *)data);
  return array;
}

// Java strings take modified UTF-8, which can't hold every byte sequence, so text comes as bytes and
// becomes a String on the Kotlin side.
static jbyteArray text(JNIEnv *env, GhosttyString s) { return bytes(env, s.ptr, s.len); }

// A callback that threw leaves its exception pending until the library returns to Java, which then
// throws it. Until then, calling Java again isn't allowed, so the callbacks do nothing.
static bool failed(Term *g) { return (*g->env)->ExceptionCheck(g->env); }

static void writePty(GhosttyTerminal t, void *user, const uint8_t *data, size_t len) {
  Term *g = user;
  if (failed(g)) return;
  jbyteArray array = bytes(g->env, data, len);
  (*g->env)->CallVoidMethod(g->env, g->owner, onReply, array);
  (*g->env)->DeleteLocalRef(g->env, array);
}

static void bell(GhosttyTerminal t, void *user) {
  Term *g = user;
  if (failed(g)) return;
  (*g->env)->CallVoidMethod(g->env, g->owner, onBell);
}

static void titleChanged(GhosttyTerminal t, void *user) {
  Term *g = user;
  if (failed(g)) return;
  GhosttyString title = {0};
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_TITLE, &title);
  jbyteArray array = text(g->env, title);
  (*g->env)->CallVoidMethod(g->env, g->owner, onTitle, array);
  (*g->env)->DeleteLocalRef(g->env, array);
}

// Writes from OSC 52 and the like. Only plain text reaches the clipboard.
static void clipboardWrite(GhosttyTerminal t, void *user, const GhosttyClipboardWrite *write) {
  Term *g = user;
  GhosttyClipboardWriteReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardWriteReply);
  reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_UNSUPPORTED;
  for (size_t i = 0; !failed(g) && i < write->contents_len; i++) {
    const GhosttyClipboardContent *content = &write->contents[i];
    if (content->mime.len >= 10 && memcmp(content->mime.ptr, "text/plain", 10) == 0) {
      jbyteArray array = text(g->env, content->data);
      (*g->env)->CallVoidMethod(g->env, g->owner, onCopy, array);
      (*g->env)->DeleteLocalRef(g->env, array);
      reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS;
      break;
    }
  }
  write->reply(write, &reply);
}

static void notification(GhosttyTerminal t, void *user, const GhosttyTerminalDesktopNotification *n) {
  Term *g = user;
  if (failed(g)) return;
  jbyteArray title = text(g->env, n->title), body = text(g->env, n->body);
  (*g->env)->CallVoidMethod(g->env, g->owner, onNotify, title, body);
  (*g->env)->DeleteLocalRef(g->env, title);
  (*g->env)->DeleteLocalRef(g->env, body);
}

// A program began or ended a synchronized update (DEC mode 2026), or a resize or reset ended one. When
// one begins, the screen still shows the last frame the program finished: it is kept to draw until the
// update ends, so a frame never shows half drawn, even when the next begins before a draw.
static void renderHold(GhosttyTerminal t, void *user, bool held) {
  Term *g = user;
  if (held) ghostty_render_state_update(g->render, t);
  if (failed(g)) return;
  (*g->env)->CallVoidMethod(g->env, g->owner, onHold, (jboolean)held);
}

static void setScrollback(GhosttyTerminal t, jlong lines) {
  size_t maxLines = (size_t)lines, maxBytes = SIZE_MAX;
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES, &maxLines);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &maxBytes);
}

// Frees what adopt made. Each free function accepts NULL, so a half-made Term frees too.
static void release(Term *g) {
  ghostty_tracked_grid_ref_free(g->top);
  ghostty_mouse_event_free(g->click);
  ghostty_mouse_encoder_free(g->mouse);
  ghostty_key_event_free(g->key);
  ghostty_key_encoder_free(g->keys);
  ghostty_render_state_row_cells_free(g->cells);
  ghostty_render_state_row_iterator_free(g->rows);
  ghostty_render_state_free(g->render);
  free(g);
}

// Wraps terminal t for owner, or frees t and returns 0 when something can't be made.
static jlong adopt(JNIEnv *env, jobject owner, GhosttyTerminal t, jlong scrollback) {
  Term *g = calloc(1, sizeof(Term));
  GhosttyPoint origin = {.tag = GHOSTTY_POINT_TAG_ACTIVE};
  if (!g || ghostty_render_state_new(NULL, &g->render) || ghostty_render_state_row_iterator_new(NULL, &g->rows) ||
      ghostty_render_state_row_cells_new(NULL, &g->cells) || ghostty_key_encoder_new(NULL, &g->keys) ||
      ghostty_key_event_new(NULL, &g->key) || ghostty_mouse_encoder_new(NULL, &g->mouse) ||
      ghostty_mouse_event_new(NULL, &g->click) || ghostty_terminal_grid_ref_track(t, origin, &g->top)) {
    if (g) release(g);
    ghostty_terminal_free(t);
    return 0;
  }
  g->terminal = t;
  g->owner = (*env)->NewGlobalRef(env, owner);
  uint64_t noImages = 0;
  bool skipSameCell = true;
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_USERDATA, g);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void *)writePty);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_BELL, (const void *)bell);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_TITLE_CHANGED, (const void *)titleChanged);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE, (const void *)clipboardWrite);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_DESKTOP_NOTIFICATION, (const void *)notification);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_RENDER_HOLD, (const void *)renderHold);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_STORAGE_LIMIT, &noImages);
  ghostty_mouse_encoder_set(g->mouse, GHOSTTY_MOUSE_ENCODER_OPT_TRACK_LAST_CELL, &skipSameCell);
  setScrollback(t, scrollback);
  return (jlong)(intptr_t)g;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  JNIEnv *env;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass cls = (*env)->FindClass(env, "com/bekti/bektty/terminal/Ghostty");
  if (!cls) return JNI_ERR;
  onReply = (*env)->GetMethodID(env, cls, "onReply", "([B)V");
  onBell = (*env)->GetMethodID(env, cls, "onBell", "()V");
  onTitle = (*env)->GetMethodID(env, cls, "onTitle", "([B)V");
  onCopy = (*env)->GetMethodID(env, cls, "onCopy", "([B)V");
  onNotify = (*env)->GetMethodID(env, cls, "onNotify", "([B[B)V");
  onHold = (*env)->GetMethodID(env, cls, "onHold", "(Z)V");
  if (!onReply || !onBell || !onTitle || !onCopy || !onNotify || !onHold) return JNI_ERR;
  return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeNew(
    JNIEnv *env, jobject owner, jint columns, jint rows, jlong scrollback) {
  GhosttyTerminal t;
  if (ghostty_terminal_new(NULL, &t, (uint16_t)columns, (uint16_t)rows)) return 0;
  return adopt(env, owner, t, scrollback);
}

// A terminal restored from a snapshot, as Rex sends when a pane's stream starts. 0 when it can't be read.
JNIEXPORT jlong JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeDecode(
    JNIEnv *env, jobject owner, jbyteArray snapshot, jint length, jlong scrollback) {
  jbyte *data = (*env)->GetByteArrayElements(env, snapshot, NULL);
  if (!data) return 0;
  GhosttySnapshotDecoder decoder;
  GhosttyTerminal t = NULL;
  if (ghostty_snapshot_decoder_new_buf(NULL, &decoder, (const uint8_t *)data, (size_t)length) == GHOSTTY_SUCCESS) {
    bool compress = true;
    uint64_t noImages = 0;
    ghostty_snapshot_decoder_set(decoder, GHOSTTY_SNAPSHOT_DECODER_OPT_COMPRESS_HISTORY, &compress);
    ghostty_snapshot_decoder_set(decoder, GHOSTTY_SNAPSHOT_DECODER_OPT_KITTY_IMAGE_STORAGE_LIMIT, &noImages);
    if (ghostty_snapshot_decoder_decode(decoder, &t) != GHOSTTY_SUCCESS) t = NULL;
    ghostty_snapshot_decoder_free(decoder);
  }
  (*env)->ReleaseByteArrayElements(env, snapshot, data, JNI_ABORT);
  return t ? adopt(env, owner, t, scrollback) : 0;
}

JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeFree(JNIEnv *env, jobject owner, jlong handle) {
  Term *g = term(handle);
  GhosttyTerminal t = g->terminal;
  (*env)->DeleteGlobalRef(env, g->owner);
  release(g);
  ghostty_terminal_free(t);
}

static size_t historyRows(GhosttyTerminal t) {
  size_t rows = 0;
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_SCROLLBACK_ROWS, &rows);
  return rows;
}

// Writes program output and returns how many rows it scrolled into history.
JNIEXPORT jint JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeWrite(
    JNIEnv *env, jobject owner, jlong handle, jbyteArray data, jint offset, jint length) {
  Term *g = term(handle);
  GhosttyPoint origin = {.tag = GHOSTTY_POINT_TAG_ACTIVE};
  ghostty_tracked_grid_ref_set(g->top, g->terminal, origin);
  GhosttyTerminalScreen before = GHOSTTY_TERMINAL_SCREEN_PRIMARY, after = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
  ghostty_terminal_get(g->terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &before);
  uint8_t *copy = malloc((size_t)length);
  if (!copy) return 0;
  (*env)->GetByteArrayRegion(env, data, offset, length, (jbyte *)copy);
  g->env = env;
  ghostty_terminal_vt_write(g->terminal, copy, (size_t)length);
  free(copy);
  // After a switch to the other screen, the rows of this one didn't move.
  ghostty_terminal_get(g->terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &after);
  if (after != before) return 0;
  size_t history = historyRows(g->terminal);
  GhosttyPointCoordinate was;
  if (ghostty_tracked_grid_ref_point(g->top, GHOSTTY_POINT_TAG_SCREEN, &was) != GHOSTTY_SUCCESS) {
    // The old top row fell out of the history: all of it moved past.
    uint16_t rows = 0;
    ghostty_terminal_get(g->terminal, GHOSTTY_TERMINAL_DATA_ROWS, &rows);
    return (jint)(history + rows);
  }
  return was.y < history ? (jint)(history - was.y) : 0;
}

JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeResize(
    JNIEnv *env, jobject owner, jlong handle, jint columns, jint rows) {
  Term *g = term(handle);
  g->env = env;
  ghostty_terminal_resize(g->terminal, (uint16_t)columns, (uint16_t)rows, CELL_WIDTH_PX, CELL_HEIGHT_PX);
}

static GhosttyColorRgb rgb(jint argb) {
  return (GhosttyColorRgb){.r = (uint8_t)(argb >> 16), .g = (uint8_t)(argb >> 8), .b = (uint8_t)argb};
}

static jint argb(GhosttyColorRgb c) { return (jint)(0xFF000000u | (uint32_t)c.r << 16 | (uint32_t)c.g << 8 | c.b); }

// The default colors: the 16 ANSI colors of ansi, over Ghostty's own 256-color palette.
JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeColors(
    JNIEnv *env, jobject owner, jlong handle, jint foreground, jint background, jint cursor, jintArray ansi) {
  GhosttyTerminal t = term(handle)->terminal;
  GhosttyColorRgb fg = rgb(foreground), bg = rgb(background), cur = rgb(cursor), palette[256];
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, NULL);
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE_DEFAULT, palette);
  jint colors[16];
  (*env)->GetIntArrayRegion(env, ansi, 0, 16, colors);
  for (int i = 0; i < 16; i++) palette[i] = rgb(colors[i]);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, palette);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &fg);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &bg);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, &cur);
}

JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeHistoryLimit(
    JNIEnv *env, jobject owner, jlong handle, jlong rows) {
  setScrollback(term(handle)->terminal, rows);
}

// One bounded step of compressing history: true while more remains for this idle spell.
JNIEXPORT jboolean JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeCompress(
    JNIEnv *env, jobject owner, jlong handle) {
  GhosttyTerminalCompressionResult result = GHOSTTY_TERMINAL_COMPRESSION_RESULT_UNSUPPORTED;
  ghostty_terminal_compress(term(handle)->terminal, GHOSTTY_TERMINAL_COMPRESSION_MODE_INCREMENTAL, &result);
  return result == GHOSTTY_TERMINAL_COMPRESSION_RESULT_PENDING;
}

// Changes whenever what compressing would act on changes.
JNIEXPORT jlong JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeActivity(
    JNIEnv *env, jobject owner, jlong handle) {
  uint64_t activity = 0;
  ghostty_terminal_compression_activity(term(handle)->terminal, &activity);
  return (jlong)activity;
}

// The physical memory both screens' pages use.
JNIEXPORT jlong JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeResidentBytes(
    JNIEnv *env, jobject owner, jlong handle) {
  GhosttyTerminalMemoryUsage usage = GHOSTTY_INIT_SIZED(GhosttyTerminalMemoryUsage);
  ghostty_terminal_get(term(handle)->terminal, GHOSTTY_TERMINAL_DATA_MEMORY_USAGE, &usage);
  return (jlong)(usage.primary_resident_bytes + usage.alternate_resident_bytes);
}

// The cursor style programs return to with CSI 0 q: a GhosttyCursorStyle.
JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeCursorStyle(
    JNIEnv *env, jobject owner, jlong handle, jint style) {
  GhosttyCursorStyle value = (GhosttyCursorStyle)style;
  ghostty_terminal_set(term(handle)->terminal, GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_STYLE, &value);
}

JNIEXPORT jbyteArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeTitle(
    JNIEnv *env, jobject owner, jlong handle) {
  GhosttyString title = {0};
  ghostty_terminal_get(term(handle)->terminal, GHOSTTY_TERMINAL_DATA_TITLE, &title);
  return text(env, title);
}

static bool mode(GhosttyTerminal t, uint16_t number) {
  GhosttyTerminalModeConfig config = {.mode = ghostty_mode_new(number, false)};
  return ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_MODE, &config) == GHOSTTY_SUCCESS && config.value;
}

static GhosttyTerminalScrollbar scrollbar(GhosttyTerminal t) {
  GhosttyTerminalScrollbar bar = {0};
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &bar);
  return bar;
}

// Fills out with: columns, rows, history rows, rows scrolled back, the MODE_ bits, Kitty keyboard flags.
JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeState(
    JNIEnv *env, jobject owner, jlong handle, jintArray out) {
  GhosttyTerminal t = term(handle)->terminal;
  uint16_t columns = 0, rows = 0;
  GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
  GhosttyMouseTrackingMode mouse = GHOSTTY_MOUSE_TRACKING_NONE;
  GhosttyKittyKeyFlags kitty = 0;
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_COLS, &columns);
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_ROWS, &rows);
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen);
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING, &mouse);
  ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_KITTY_KEYBOARD_FLAGS, &kitty);
  GhosttyTerminalScrollbar bar = scrollbar(t);
  jint modes = (mouse != GHOSTTY_MOUSE_TRACKING_NONE ? MODE_MOUSE : 0) |
               (screen == GHOSTTY_TERMINAL_SCREEN_ALTERNATE ? MODE_ALTERNATE : 0) |
               (mode(t, 1004) ? MODE_FOCUS : 0);
  jint state[6] = {columns, rows, (jint)historyRows(t), (jint)(bar.total - bar.offset - bar.len), modes, kitty};
  (*env)->SetIntArrayRegion(env, out, 0, 6, state);
}

// Shows the screen scrolled back by rows, 0 being the live screen.
JNIEXPORT void JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeScrollBack(
    JNIEnv *env, jobject owner, jlong handle, jint rows) {
  GhosttyTerminal t = term(handle)->terminal;
  // The live screen follows new output. A row of history stays in view as output arrives.
  GhosttyTerminalScrollViewport to = {.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM};
  if (rows > 0) {
    GhosttyTerminalScrollbar bar = scrollbar(t);
    uint64_t top = bar.total - bar.len;
    to.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_ROW;
    to.value.row = (uint64_t)rows >= top ? 0 : (size_t)(top - (uint64_t)rows);
  }
  ghostty_terminal_scroll_viewport(t, to);
}

static GhosttyColorRgb paletteColor(const GhosttyColorRgb *palette, GhosttyStyleColor c, bool brighten) {
  uint8_t index = c.value.palette;
  if (brighten && index < 8) index += 8;
  return palette[index];
}

/*
 * Copies the screen as shown, scrolled back or not, into frame: HEADER_INTS ints of header, then
 * CELL_INTS ints per cell, row by row, then the extra code points of each grapheme cluster as
 * cell index, count, code points, and a final -1. Colors are 0xAARRGGBB, 0 for the default.
 * Returns the ints used, or minus the ints needed when frame is too small. Unless live, it copies the
 * screen as of the last frame a program finished, as while it draws the next with synchronized
 * output. A screen that hasn't changed is already in the buffer and isn't copied again.
 */
JNIEXPORT jint JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeFrame(
    JNIEnv *env, jobject owner, jlong handle, jobject buffer, jboolean live) {
  Term *g = term(handle);
  int32_t *frame = (*env)->GetDirectBufferAddress(env, buffer);
  jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer) / 4;
  if (!frame || (live && ghostty_render_state_update(g->render, g->terminal))) return 0;
  uint16_t columns = 0, rows = 0;
  GhosttyRenderStateColors colors = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
  GhosttyRenderStateCursor cursor = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
  ghostty_render_state_get(g->render, GHOSTTY_RENDER_STATE_DATA_COLS, &columns);
  ghostty_render_state_get(g->render, GHOSTTY_RENDER_STATE_DATA_ROWS, &rows);
  ghostty_render_state_get(g->render, GHOSTTY_RENDER_STATE_DATA_COLORS, &colors);
  ghostty_render_state_get(g->render, GHOSTTY_RENDER_STATE_DATA_CURSOR, &cursor);
  jlong needed = HEADER_INTS + (jlong)columns * rows * CELL_INTS + 1;
  if (needed > capacity) return (jint)-needed;
  frame[0] = columns;
  frame[1] = rows;
  frame[2] = argb(colors.background);
  frame[3] = argb(colors.foreground);
  frame[4] = colors.cursor_has_value ? argb(colors.cursor) : 0;
  frame[5] = cursor.viewport_has_value && cursor.visible ? cursor.viewport_x : -1;
  frame[6] = cursor.viewport_has_value ? cursor.viewport_y : -1;
  frame[7] = cursor.visual_style;
  // Cells that haven't changed are in this buffer already. The header above can change without them.
  GhosttyRenderStateDirty dirty = GHOSTTY_RENDER_STATE_DIRTY_FULL;
  ghostty_render_state_get(g->render, GHOSTTY_RENDER_STATE_DATA_DIRTY, &dirty);
  if (dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE && frame == g->frame) return g->frameInts;
  int32_t *cells = frame + HEADER_INTS;
  jlong extra = needed - 1;
  if (ghostty_render_state_get(g->render, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &g->rows)) return 0;
  for (uint16_t y = 0; y < rows && ghostty_render_state_row_iterator_next(g->rows); y++) {
    if (ghostty_render_state_row_get(g->rows, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &g->cells)) return 0;
    for (uint16_t x = 0; x < columns && ghostty_render_state_row_cells_next(g->cells); x++) {
      int32_t *cell = cells + ((jlong)y * columns + x) * CELL_INTS;
      GhosttyCell raw = 0;
      GhosttyStyle style = {0};
      GhosttyColorRgb color;
      uint32_t codepoint = 0, graphemes = 0;
      GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
      ghostty_render_state_row_cells_get(g->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw);
      ghostty_render_state_row_cells_get(g->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style);
      ghostty_render_state_row_cells_get(g->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &graphemes);
      ghostty_cell_get(raw, GHOSTTY_CELL_DATA_CODEPOINT, &codepoint);
      ghostty_cell_get(raw, GHOSTTY_CELL_DATA_WIDE, &wide);
      cell[0] = (int32_t)codepoint;
      // Bold text in one of the 8 basic colors takes its bright color, as in xterm.
      if (style.fg_color.tag == GHOSTTY_STYLE_COLOR_PALETTE && (style.flags & GHOSTTY_STYLE_FLAG_BOLD)) {
        cell[1] = argb(paletteColor(colors.palette, style.fg_color, true));
      } else {
        cell[1] = ghostty_render_state_row_cells_get(g->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &color)
                      ? 0 : argb(color);
      }
      cell[2] = ghostty_render_state_row_cells_get(g->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &color)
                    ? 0 : argb(color);
      cell[3] = 0;
      int32_t attrs = style.flags | (int32_t)wide << ATTR_WIDE_SHIFT;
      if (style.underline_color.tag == GHOSTTY_STYLE_COLOR_PALETTE) {
        cell[3] = argb(paletteColor(colors.palette, style.underline_color, false));
        attrs |= ATTR_UNDERLINE_COLOR;
      } else if (style.underline_color.tag == GHOSTTY_STYLE_COLOR_RGB) {
        cell[3] = argb(style.underline_color.value.rgb);
        attrs |= ATTR_UNDERLINE_COLOR;
      }
      if (graphemes > 1) attrs |= ATTR_GRAPHEMES;
      cell[4] = attrs;
      if (graphemes > 1) {
        if (extra + 2 + graphemes >= capacity) return (jint)-(extra + 2 + graphemes + 1);
        uint32_t *codepoints = (uint32_t *)(frame + extra + 2);
        GhosttyCodepointBuffer buf = {.ptr = codepoints, .cap = graphemes};
        ghostty_render_state_row_cells_get(g->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &buf);
        frame[extra] = (int32_t)((jlong)y * columns + x);
        frame[extra + 1] = (int32_t)(graphemes - 1);
        // The base code point is already in the cell: keep the extra ones only.
        memmove(codepoints, codepoints + 1, (graphemes - 1) * sizeof(uint32_t));
        extra += 2 + graphemes - 1;
      }
    }
  }
  frame[extra] = -1;
  ghostty_render_state_clean(g->render);
  g->frame = frame;
  g->frameInts = (jint)(extra + 1);
  return g->frameInts;
}

// The cell at column x of row, counted from the top of the screen and negative in history.
static bool cellRef(GhosttyTerminal t, jint x, jint row, GhosttyGridRef *ref) {
  GhosttyPoint p = {.tag = row >= 0 ? GHOSTTY_POINT_TAG_ACTIVE : GHOSTTY_POINT_TAG_HISTORY};
  jlong y = row >= 0 ? row : (jlong)historyRows(t) + row;
  if (x < 0 || y < 0) return false;
  p.value.coordinate.x = (uint16_t)x;
  p.value.coordinate.y = (uint32_t)y;
  return ghostty_terminal_grid_ref(t, p, ref) == GHOSTTY_SUCCESS;
}

/*
 * Fills out with the code point in each column of row: 0 for none, -1 for the second column of a wide
 * character. Returns 1 when the row wraps onto the next, 0 when it doesn't, and -1 for no such row.
 */
JNIEXPORT jint JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeRow(
    JNIEnv *env, jobject owner, jlong handle, jint row, jintArray out) {
  GhosttyTerminal t = term(handle)->terminal;
  jint columns = (*env)->GetArrayLength(env, out);
  jint *codepoints = (*env)->GetIntArrayElements(env, out, NULL);
  if (!codepoints) return -1;
  jint wrapped = -1;
  for (jint x = 0; x < columns; x++) {
    GhosttyGridRef ref = {0};
    if (!cellRef(t, x, row, &ref)) break;
    GhosttyCell cell = 0;
    uint32_t codepoint = 0;
    GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
    ghostty_grid_ref_cell(&ref, &cell);
    ghostty_cell_get(cell, GHOSTTY_CELL_DATA_CODEPOINT, &codepoint);
    ghostty_cell_get(cell, GHOSTTY_CELL_DATA_WIDE, &wide);
    codepoints[x] = wide == GHOSTTY_CELL_WIDE_SPACER_TAIL ? -1 : (jint)codepoint;
    if (x == 0) {
      GhosttyRow r = 0;
      bool wrap = false;
      ghostty_grid_ref_row(&ref, &r);
      ghostty_row_get(r, GHOSTTY_ROW_DATA_WRAP, &wrap);
      wrapped = wrap;
    }
  }
  (*env)->ReleaseIntArrayElements(env, out, codepoints, 0);
  return wrapped;
}

// The address of the OSC 8 hyperlink at a cell, as UTF-8, or null.
JNIEXPORT jbyteArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeLink(
    JNIEnv *env, jobject owner, jlong handle, jint column, jint row) {
  GhosttyGridRef ref = {0};
  if (!cellRef(term(handle)->terminal, column, row, &ref)) return NULL;
  size_t len = 0;
  if (ghostty_grid_ref_hyperlink_uri(&ref, NULL, 0, &len) != GHOSTTY_OUT_OF_SPACE) return NULL;
  uint8_t *uri = malloc(len);
  jbyteArray link = uri && ghostty_grid_ref_hyperlink_uri(&ref, uri, len, &len) == GHOSTTY_SUCCESS
                        ? bytes(env, uri, len) : NULL;
  free(uri);
  return link;
}

// The text from one cell to another, inclusive, with wrapped lines joined, as Ghostty copies it.
JNIEXPORT jbyteArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeText(
    JNIEnv *env, jobject owner, jlong handle, jint startColumn, jint startRow, jint endColumn, jint endRow) {
  GhosttyTerminal t = term(handle)->terminal;
  GhosttySelection selection = {0};
  if (!cellRef(t, startColumn, startRow, &selection.start) || !cellRef(t, endColumn, endRow, &selection.end)) {
    return bytes(env, NULL, 0);
  }
  GhosttyFormatter formatter;
  if (ghostty_formatter_terminal_new(NULL, &formatter, t)) return bytes(env, NULL, 0);
  bool unwrap = true;
  ghostty_formatter_set(formatter, GHOSTTY_FORMATTER_OPT_UNWRAP, &unwrap);
  ghostty_formatter_set(formatter, GHOSTTY_FORMATTER_OPT_SELECTION, &selection);
  uint8_t *out = NULL;
  size_t len = 0;
  jbyteArray result = ghostty_formatter_format_alloc(formatter, NULL, &out, &len) == GHOSTTY_SUCCESS
                          ? bytes(env, out, len) : bytes(env, NULL, 0);
  ghostty_free(NULL, out, len);
  ghostty_formatter_free(formatter);
  return result;
}

// Every place needle appears, ignoring the case of ASCII letters, as start column, start row, end
// column, end row, newest first.
JNIEXPORT jintArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeFind(
    JNIEnv *env, jobject owner, jlong handle, jbyteArray needle) {
  GhosttyTerminal t = term(handle)->terminal;
  GhosttySearch search;
  if (ghostty_search_new(NULL, &search, t)) return (*env)->NewIntArray(env, 0);
  jsize length = (*env)->GetArrayLength(env, needle);
  jbyte *data = (*env)->GetByteArrayElements(env, needle, NULL);
  GhosttyString text = {.ptr = (const uint8_t *)data, .len = (size_t)length};
  ghostty_search_set(search, GHOSTTY_SEARCH_OPT_NEEDLE, &text);
  (*env)->ReleaseByteArrayElements(env, needle, data, JNI_ABORT);
  ghostty_search_run(search);
  GhosttySelectionBuffer matches = {0};
  ghostty_search_get(search, GHOSTTY_SEARCH_DATA_MATCHES, &matches);
  matches.ptr = matches.len ? malloc(matches.len * sizeof(GhosttySelection)) : NULL;
  matches.cap = matches.ptr ? matches.len : 0;
  if (matches.cap) ghostty_search_get(search, GHOSTTY_SEARCH_DATA_MATCHES, &matches);
  jint *found = calloc(matches.cap * 4 + 1, sizeof(jint));
  jsize count = 0;
  jlong history = (jlong)historyRows(t);
  for (size_t i = 0; found && i < matches.cap; i++) {
    GhosttyPointCoordinate start, end;
    if (ghostty_terminal_point_from_grid_ref(t, &matches.ptr[i].start, GHOSTTY_POINT_TAG_SCREEN, &start) ||
        ghostty_terminal_point_from_grid_ref(t, &matches.ptr[i].end, GHOSTTY_POINT_TAG_SCREEN, &end)) {
      continue;
    }
    found[count++] = start.x;
    found[count++] = (jint)((jlong)start.y - history);
    found[count++] = end.x;
    found[count++] = (jint)((jlong)end.y - history);
  }
  jintArray result = (*env)->NewIntArray(env, count);
  if (result && count) (*env)->SetIntArrayRegion(env, result, 0, count, found);
  free(found);
  free(matches.ptr);
  ghostty_search_free(search);
  return result;
}

/*
 * What a key sends: key is a GhosttyKey, mods GhosttyMods, action a GhosttyKeyAction, and text what
 * the key types without Ctrl or Alt, if anything. Encoded for the program's keyboard modes.
 */
JNIEXPORT jbyteArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeKey(
    JNIEnv *env, jobject owner, jlong handle, jint key, jint mods, jint action, jbyteArray text, jint unshifted) {
  Term *g = term(handle);
  jbyte *chars = text ? (*env)->GetByteArrayElements(env, text, NULL) : NULL;
  GhosttyString utf8 = {.ptr = (const uint8_t *)chars, .len = chars ? (size_t)(*env)->GetArrayLength(env, text) : 0};
  ghostty_key_encoder_set_from_terminal(g->keys, g->terminal);
  ghostty_key_event_set_action(g->key, (GhosttyKeyAction)action);
  ghostty_key_event_set_key(g->key, (GhosttyKey)key);
  ghostty_key_event_set_mods(g->key, (GhosttyMods)mods);
  ghostty_key_event_set_utf8(g->key, utf8);
  ghostty_key_event_set_unshifted_codepoint(g->key, (uint32_t)unshifted);
  uint8_t out[128];
  size_t written = 0;
  GhosttyResult result = ghostty_key_encoder_encode(g->keys, g->key, out, sizeof(out), &written);
  ghostty_key_event_set_utf8(g->key, (GhosttyString){0});
  if (chars) (*env)->ReleaseByteArrayElements(env, text, chars, JNI_ABORT);
  return bytes(env, out, result == GHOSTTY_SUCCESS ? written : 0);
}

/*
 * What a mouse event sends to a program that tracks the mouse: action a GhosttyMouseAction, button a
 * GhosttyMouseButton or 0 for none, mods GhosttyMods, at a cell of the screen. Empty when it sends nothing.
 */
JNIEXPORT jbyteArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativeMouse(
    JNIEnv *env, jobject owner, jlong handle, jint action, jint button, jint mods, jint column, jint row,
    jboolean pressed) {
  Term *g = term(handle);
  uint16_t columns = 0, rows = 0;
  ghostty_terminal_get(g->terminal, GHOSTTY_TERMINAL_DATA_COLS, &columns);
  ghostty_terminal_get(g->terminal, GHOSTTY_TERMINAL_DATA_ROWS, &rows);
  // Positions are in cells, so each cell is one pixel square.
  GhosttyMouseEncoderSize size = GHOSTTY_INIT_SIZED(GhosttyMouseEncoderSize);
  size.screen_width = columns;
  size.screen_height = rows;
  size.cell_width = 1;
  size.cell_height = 1;
  bool down = pressed;
  ghostty_mouse_encoder_set_from_terminal(g->mouse, g->terminal);
  ghostty_mouse_encoder_set(g->mouse, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &size);
  ghostty_mouse_encoder_set(g->mouse, GHOSTTY_MOUSE_ENCODER_OPT_ANY_BUTTON_PRESSED, &down);
  ghostty_mouse_event_set_action(g->click, (GhosttyMouseAction)action);
  if (button) {
    ghostty_mouse_event_set_button(g->click, (GhosttyMouseButton)button);
  } else {
    ghostty_mouse_event_clear_button(g->click);
  }
  ghostty_mouse_event_set_mods(g->click, (GhosttyMods)mods);
  ghostty_mouse_event_set_position(g->click, (GhosttyMousePosition){.x = column + 0.5f, .y = row + 0.5f});
  uint8_t out[64];
  size_t written = 0;
  GhosttyResult result = ghostty_mouse_encoder_encode(g->mouse, g->click, out, sizeof(out), &written);
  return bytes(env, out, result == GHOSTTY_SUCCESS ? written : 0);
}

// Pasted text, made safe and bracketed when the program asked for bracketed paste.
JNIEXPORT jbyteArray JNICALL Java_com_bekti_bektty_terminal_Ghostty_nativePaste(
    JNIEnv *env, jobject owner, jlong handle, jbyteArray text) {
  jsize length = (*env)->GetArrayLength(env, text);
  char *data = malloc((size_t)length + 1);
  if (!data) return bytes(env, NULL, 0);
  (*env)->GetByteArrayRegion(env, text, 0, length, (jbyte *)data);
  bool bracketed = mode(term(handle)->terminal, 2004);
  size_t needed = 0;
  ghostty_paste_encode(data, (size_t)length, bracketed, NULL, 0, &needed);
  uint8_t *out = malloc(needed + 1);
  jbyteArray result = bytes(env, NULL, 0);
  if (out && ghostty_paste_encode(data, (size_t)length, bracketed, out, needed, &needed) == GHOSTTY_SUCCESS) {
    result = bytes(env, out, needed);
  }
  free(out);
  free(data);
  return result;
}
