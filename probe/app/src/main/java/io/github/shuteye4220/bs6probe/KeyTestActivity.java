package io.github.shuteye4220.bs6probe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Logs every key press and keyboard (IME) call that reaches an ordinary app, the way a game
 * window would receive them. This is what decides whether audio games (for example in
 * VoxDeck) can be played with the Perkins keyboard. Three modes:
 *
 * <ol start="0">
 *   <li>plain keys: no keyboard connection, like a view that only handles key events;
 *   <li>raw keyboard connection (TYPE_NULL): what many game and terminal views ask for;
 *   <li>text keyboard connection (TYPE_CLASS_TEXT): like a text field.
 * </ol>
 *
 * <p>Press Back twice within 1.5 seconds to finish. Home also ends the test. Either way the log
 * goes to {@link #takeLog()}, which the main screen shows, saves and shares like a probe report.
 * Nothing is sent anywhere and no key does anything while the test runs.
 */
public class KeyTestActivity extends Activity implements TextToSpeech.OnInitListener {
  static final String EXTRA_MODE = "mode";
  static final String[] MODE_NAMES = {
    "plain keys, no keyboard connection",
    "raw keyboard connection (TYPE_NULL)",
    "text keyboard connection (text field)",
  };
  static final String PREFS = "probe";
  static final String PREF_SPEAK = "speakKeys";
  private static final int MAX_EVENTS = 2000;
  private static final long DOUBLE_BACK_MS = 1500;

  // The finished log, handed to MainActivity. Only touched on the main thread.
  private static List<String> finishedLog;
  private static String finishedMode;

  private final List<String> log = new ArrayList<>();
  private int mode;
  private long startMs;
  private int events;
  private long lastBackUpMs;
  private boolean handedOver;
  private TextToSpeech tts;
  private boolean ttsReady;

  static Intent intent(Context context, int mode) {
    return new Intent(context, KeyTestActivity.class).putExtra(EXTRA_MODE, mode);
  }

  /** The log of the last finished test, once; null if there is none. */
  static List<String> takeLog() {
    List<String> result = finishedLog;
    finishedLog = null;
    return result;
  }

  static String takenMode() {
    return finishedMode;
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    mode = getIntent().getIntExtra(EXTRA_MODE, 0);
    if (mode < 0 || mode >= MODE_NAMES.length) mode = 0;
    startMs = SystemClock.uptimeMillis();
    header();

    // A screen timeout would stop the activity and end the test early.
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    ProbeView view = new ProbeView(this, mode);
    setContentView(view);
    view.requestFocus();
    if (mode != 0) {
      view.post(
          () -> {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
          });
    }
    if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_SPEAK, true)) {
      tts = new TextToSpeech(this, this);
    }
  }

  /** What shapes key delivery: the device, its input devices, screen readers and keyboard. */
  private void header() {
    log.add("== Key test " + (mode + 1) + ": " + MODE_NAMES[mode] + " ==");
    log.add(Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
        + ", firmware " + Build.DISPLAY);
    for (int id : InputDevice.getDeviceIds()) {
      InputDevice d = InputDevice.getDevice(id);
      if (d == null) continue;
      log.add(String.format(Locale.ROOT, "Input device %d: %s, vendor %04x, product %04x, %s%s, sources %s",
          id, d.getName(), d.getVendorId(), d.getProductId(), Probe.keyboardType(d.getKeyboardType()),
          d.isVirtual() ? ", virtual" : "", Probe.sources(d.getSources())));
    }
    AccessibilityManager am = getSystemService(AccessibilityManager.class);
    if (am != null) {
      for (AccessibilityServiceInfo info :
          am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
        boolean filters = (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0;
        log.add("Screen reader/accessibility service on: " + info.getId()
            + (filters ? ", can intercept key presses" : ""));
      }
    }
    log.add("Current keyboard: "
        + Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD));
    log.add("== Events: seconds from start, how it arrived, details ==");
  }

  @Override
  public void onInit(int status) {
    ttsReady = status == TextToSpeech.SUCCESS;
    speak("Key test ready. Press back twice quickly to finish.");
  }

  private void speak(String text) {
    if (tts != null && ttsReady) tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "probe");
  }

  private boolean room() {
    if (events < MAX_EVENTS) {
      events++;
      return true;
    }
    if (events == MAX_EVENTS) {
      events++;
      log.add("Stopped logging after " + MAX_EVENTS + " events.");
      speak("Log full.");
    }
    return false;
  }

  void logKey(KeyEvent e, String via) {
    if (room()) log.add(describe(e, via));
    if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
      speak(keyName(e.getKeyCode()));
    }
  }

  void logIme(String what, String spoken) {
    if (room()) {
      log.add(String.format(Locale.ROOT, "+%.3fs keyboard %s",
          (SystemClock.uptimeMillis() - startMs) / 1000.0, what));
    }
    if (spoken != null) speak(spoken);
  }

  private String describe(KeyEvent e, String via) {
    InputDevice dev = e.getDevice();
    int ch = e.getUnicodeChar();
    String chText = ch > 0 && !Character.isISOControl(ch)
        ? " char '" + new String(Character.toChars(ch)) + "'" : "";
    String action = e.getAction() == KeyEvent.ACTION_DOWN ? "down"
        : e.getAction() == KeyEvent.ACTION_UP ? "up" : "action " + e.getAction();
    return String.format(Locale.ROOT,
        "+%.3fs %s %s %s, scan %d, meta 0x%x, device %d %s, sources %s, repeat %d, flags 0x%x%s",
        (e.getEventTime() - startMs) / 1000.0, via, action,
        KeyEvent.keyCodeToString(e.getKeyCode()), e.getScanCode(), e.getMetaState(),
        e.getDeviceId(), dev == null ? "(none)" : dev.getName(), Probe.sources(e.getSource()),
        e.getRepeatCount(), e.getFlags(), chText);
  }

  /** "DPAD UP" from KEYCODE_DPAD_UP, for speaking. */
  private static String keyName(int keyCode) {
    String name = KeyEvent.keyCodeToString(keyCode);
    if (name.startsWith("KEYCODE_")) name = name.substring(8);
    return name.replace('_', ' ');
  }

  @Override
  public boolean dispatchKeyEvent(KeyEvent e) {
    logKey(e, "key");
    if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
      long now = SystemClock.uptimeMillis();
      if (now - lastBackUpMs < DOUBLE_BACK_MS) {
        handOver();
        finish();
      } else {
        lastBackUpMs = now;
      }
    }
    // Swallow everything, so no key changes anything during the test.
    return true;
  }

  private void handOver() {
    if (handedOver) return;
    handedOver = true;
    finishedLog = new ArrayList<>(log);
    finishedMode = "keytest" + (mode + 1);
  }

  @Override
  protected void onStop() {
    super.onStop();
    // Left with Home or the screen went off: keep what was logged and end the test.
    if (!isFinishing()) {
      handOver();
      finish();
    }
  }

  @Override
  protected void onDestroy() {
    if (tts != null) tts.shutdown();
    super.onDestroy();
  }

  /** A focusable surface that, in modes 1 and 2, opens a keyboard connection and logs it. */
  private static final class ProbeView extends View {
    private final KeyTestActivity owner;
    private final int mode;

    ProbeView(KeyTestActivity owner, int mode) {
      super(owner);
      this.owner = owner;
      this.mode = mode;
      setFocusable(true);
      setFocusableInTouchMode(true);
      setBackgroundColor(Color.rgb(20, 40, 60));
      setContentDescription("Key test area, " + MODE_NAMES[mode]
          + ". Press keys and chords. Press back twice quickly to finish.");
    }

    @Override
    public boolean onCheckIsTextEditor() {
      return mode != 0;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
      if (mode == 0) return null;
      out.inputType = mode == 1 ? InputType.TYPE_NULL
          : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
      out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
      owner.logIme("connection opened, input type 0x" + Integer.toHexString(out.inputType), null);
      return new LoggingConnection(this, owner);
    }
  }

  /** Records each call a keyboard makes and accepts it without changing anything. */
  private static final class LoggingConnection extends BaseInputConnection {
    private final KeyTestActivity owner;

    LoggingConnection(View view, KeyTestActivity owner) {
      super(view, false);
      this.owner = owner;
    }

    private static String quote(CharSequence text) {
      if (text == null) return "null";
      StringBuilder sb = new StringBuilder("\"");
      text.codePoints().forEach(cp -> {
        if (Character.isISOControl(cp)) sb.append(String.format(Locale.ROOT, "\\u%04x", cp));
        else sb.appendCodePoint(cp);
      });
      return sb.append('"').toString();
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
      owner.logIme("commitText " + quote(text), "typed " + text);
      return true;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
      owner.logIme("setComposingText " + quote(text), null);
      return true;
    }

    @Override
    public boolean finishComposingText() {
      owner.logIme("finishComposingText", null);
      return true;
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
      owner.logKey(event, "keyboard sendKeyEvent");
      return true;
    }

    @Override
    public boolean deleteSurroundingText(int before, int after) {
      owner.logIme("deleteSurroundingText before " + before + ", after " + after, "delete");
      return true;
    }

    @Override
    public boolean performEditorAction(int action) {
      owner.logIme("performEditorAction " + action, "editor action");
      return true;
    }

    @Override
    public boolean performContextMenuAction(int id) {
      owner.logIme("performContextMenuAction " + id, null);
      return true;
    }

    @Override
    public boolean performPrivateCommand(String action, Bundle data) {
      owner.logIme("performPrivateCommand " + action, null);
      return true;
    }

    @Override
    public boolean setSelection(int start, int end) {
      owner.logIme("setSelection " + start + ", " + end, null);
      return true;
    }
  }
}
