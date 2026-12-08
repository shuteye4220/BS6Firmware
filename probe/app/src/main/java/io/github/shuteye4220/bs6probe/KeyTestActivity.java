package io.github.shuteye4220.bs6probe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.InputType;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Logs every key press and keyboard (IME) call that reaches an ordinary app, the way a game
 * window would receive them. This is what decides whether audio games (for example in VoxDeck) can
 * be played with the Perkins keyboard. Modes:
 *
 * <ol start="0">
 *   <li>plain keys: no keyboard connection, like a view that only handles key events;
 *   <li>raw keyboard connection (TYPE_NULL): what many game and terminal views ask for;
 *   <li>text keyboard connection (TYPE_CLASS_TEXT): like a text field;
 *   <li>plain keys plus the raw braille listener: also registers a key callback with
 *       han_brailleinput, so raw Perkins events show beside the Android keys they become. The
 *       callback is always removed when the test ends, and at the latest after
 *       {@link #LISTEN_MAX_MS}.
 * </ol>
 *
 * <p>With the guide on, a {@link Coach} speaks one key or chord at a time and the test ends by
 * itself. Without it, each key is spoken as it arrives and Back twice ends the test. Home always
 * ends it. Every key is swallowed while the test runs, so no press does anything.
 */
public class KeyTestActivity extends Activity
    implements TextToSpeech.OnInitListener, Coach.Host {
  static final String EXTRA_MODE = "mode";
  static final int MODE_LISTENER = 3;
  static final String[] MODE_NAMES = {
    "plain keys, no keyboard connection",
    "raw keyboard connection (TYPE_NULL)",
    "text keyboard connection (text field)",
    "raw braille key listener",
  };
  static final String PREFS = "probe";
  static final String PREF_SPEAK = "speakKeys";
  static final String PREF_GUIDE = "guide";
  private static final int MAX_EVENTS = 3000;
  private static final long DOUBLE_BACK_MS = 1500;
  private static final long LISTEN_MAX_MS = 360_000; // the full guided routine takes about 5 min
  private static final long LISTEN_FREE_MS = 45_000; // listener without the guide
  private static final long AWAY_MAX_MS = 10 * 60_000; // leaving for longer ends the test

  // How HIMS's injected key events carry the chord in their scan code, one bit per key, laid out
  // like the keyboard: 7 3 2 1 Space 4 5 6 8, all confirmed on the BS6 mini. F2 is 0x80000.
  private static final int[] CHORD_BITS = {
    0x1000, 0x800, 0x400, 0x4000, 0x8000, 0x10000, 0x200, 0x20000,
  };
  private static final int SPACE_BIT = 0x2000;
  static final int ALL_CHORD_BITS = 0x3FE00;

  private final List<String> log = new ArrayList<>();
  private final Handler main = new Handler(Looper.getMainLooper());
  private int mode;
  private boolean guided;
  private boolean speakKeys;
  private long startMs;
  private int events;
  private int headerEnd;
  private long lastBackUpMs;
  private boolean handedOver;
  private long awaySince; // 0 while the test is on screen
  private ProbeView probeView;
  private TextToSpeech tts;
  private boolean ttsReady;
  private Coach coach;
  private volatile HanServices.Listener listener;
  private final Runnable listenLimit =
      () -> {
        mark("Listener time limit reached; removing the callback.");
        stopListener();
        say("Time's up. The braille listener is off.", "limit");
        if (!guided || coach == null || !coach.isRunning()) end();
      };

  static Intent intent(Context context, int mode) {
    return new Intent(context, KeyTestActivity.class).putExtra(EXTRA_MODE, mode);
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    mode = getIntent().getIntExtra(EXTRA_MODE, 0);
    if (mode < 0 || mode >= MODE_NAMES.length) mode = 0;
    android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
    guided = prefs.getBoolean(PREF_GUIDE, true);
    speakKeys = prefs.getBoolean(PREF_SPEAK, true);
    startMs = SystemClock.uptimeMillis();
    header();

    // A screen timeout would stop the activity and end the test early.
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    ProbeView view = new ProbeView(this, mode, guided);
    probeView = view;
    setContentView(view);
    view.requestFocus();
    if (mode == 1 || mode == 2) {
      view.post(
          () -> {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
          });
    }
    // The guide always speaks; "speak each key" only matters without it.
    if (guided || speakKeys) {
      tts = new TextToSpeech(this, this);
    } else if (mode == MODE_LISTENER) {
      startListener();
    }
  }

  /** What shapes key delivery: the device, its input devices, screen readers and keyboard. */
  private void header() {
    log.add("== Key test " + (mode + 1) + ": " + MODE_NAMES[mode] + (guided ? ", guided" : "") + " ==");
    addEnvironment(this, log);
    log.add("Chords are decoded from HIMS's scan codes.");
    log.add("\"screen reader action\" lines are commands the screen reader sent to the test area"
        + " instead of a key, such as a click for Enter.");
    headerEnd = log.size();
    log.add("== Events: seconds from start, how it arrived, details ==");
  }

  /** The date, the device, its input devices, screen readers and keyboard. */
  static void addEnvironment(Context context, List<String> log) {
    log.add(new java.util.Date() + "");
    log.add(Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
        + ", firmware " + Build.DISPLAY);
    for (int id : InputDevice.getDeviceIds()) {
      InputDevice d = InputDevice.getDevice(id);
      if (d == null) continue;
      log.add(String.format(Locale.ROOT, "Input device %d: %s, vendor %04x, product %04x, %s%s, sources %s",
          id, d.getName(), d.getVendorId(), d.getProductId(), Probe.keyboardType(d.getKeyboardType()),
          d.isVirtual() ? ", virtual" : "", Probe.sources(d.getSources())));
    }
    AccessibilityManager am = context.getSystemService(AccessibilityManager.class);
    if (am != null) {
      for (AccessibilityServiceInfo info :
          am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
        boolean filters = (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0;
        log.add("Accessibility service on: " + info.getId()
            + (filters ? ", can intercept key presses" : ""));
      }
    }
    log.add("Current keyboard: "
        + Settings.Secure.getString(
            context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD));
  }

  // ---- Speech ----

  @Override
  public void onInit(int status) {
    ttsReady = status == TextToSpeech.SUCCESS;
    if (ttsReady) {
      tts.setOnUtteranceProgressListener(
          new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {}

            @Override
            public void onDone(String id) {
              main.post(() -> { if (coach != null) coach.onSpeechDone(id); });
            }

            @Override
            public void onError(String id) {
              onDone(id);
            }
          });
    } else {
      mark("Text-to-speech isn't available, so nothing will be spoken.");
    }
    if (mode == MODE_LISTENER) startListener();
    if (guided) {
      List<Coach.Prompt> prompts = mode == MODE_LISTENER ? Coach.LISTENER_PROMPTS : Coach.KEY_PROMPTS;
      coach = new Coach(this, prompts);
      String intro = Coach.GUIDE_INTRO
          + (mode == MODE_LISTENER ? " The braille listener is on, and switches itself off at the end." : "");
      coach.start(intro);
    } else {
      say("Key test ready. Press keys and chords. Press back twice quickly to finish.", "intro");
    }
  }

  @Override
  public boolean say(String text, String utteranceId) {
    if (tts == null || !ttsReady) return false;
    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
    return true;
  }

  // ---- Coach.Host ----

  @Override
  public void mark(String line) {
    if (room()) log.add(line);
  }

  @Override
  public void onCoachFinished(List<String> results) {
    List<String> top = new ArrayList<>();
    top.add("== Results: what each prompt produced ==");
    top.addAll(results);
    log.addAll(headerEnd, top);
    headerEnd += top.size();
    // Let "That's all" be heard before leaving.
    main.postDelayed(this::end, 2500);
  }

  // ---- Logging ----

  private boolean room() {
    if (events < MAX_EVENTS) {
      events++;
      return true;
    }
    if (events == MAX_EVENTS) {
      events++;
      log.add("Stopped logging after " + MAX_EVENTS + " lines.");
    }
    return false;
  }

  private String stamp() {
    return String.format(Locale.ROOT, "+%.3fs", (SystemClock.uptimeMillis() - startMs) / 1000.0);
  }

  void logKey(KeyEvent e, String via) {
    mark(describe(e, via, stamp()));
    boolean press = e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0;
    String chord = chord(e);
    String brief = keyName(e.getKeyCode()) + (chord == null ? "" : ", from " + spokenChord(chord));
    if (coach != null && coach.isRunning()) {
      coach.onEvent(press ? brief : null);
    } else if (press && speakKeys) {
      say(brief, "key");
    }
  }

  void logIme(String what, String brief) {
    mark(stamp() + " keyboard " + what);
    if (brief == null) return;
    if (coach != null && coach.isRunning()) {
      coach.onEvent(brief);
    } else if (speakKeys) {
      say(brief, "key");
    }
  }

  private void onBrailleEvent(String event) {
    mark(stamp() + " braille listener " + event);
    String brief = brailleBrief(event);
    if (coach != null && coach.isRunning()) {
      coach.onEvent(brief);
    } else if (speakKeys) {
      say(brief, "key");
    }
  }

  // onResponse(type, keycode, "keycode meta scan"): the last number is the chord bitmask.
  private static final java.util.regex.Pattern BRAILLE_EVENT =
      java.util.regex.Pattern.compile("onResponse\\((-?\\d+), [^,]*, (?:\"[^\"]* (\\d+)\"|null)\\)");

  /** A few words for the guide: the chord a listener event carries, or its type. */
  private static String brailleBrief(String event) {
    java.util.regex.Matcher m = BRAILLE_EVENT.matcher(event);
    if (!m.find()) return "a braille event";
    if (m.group(2) != null) {
      try {
        String chord = chordFromScan(Integer.parseInt(m.group(2)));
        if (chord != null) return "braille " + spokenChord(chord);
      } catch (NumberFormatException e) {
        // Fall through.
      }
    }
    return "a braille event of type " + m.group(1);
  }

  static String describe(KeyEvent e, String via, String stamp) {
    InputDevice dev = e.getDevice();
    int ch = e.getUnicodeChar();
    String chText = ch > 0 && !Character.isISOControl(ch)
        ? " char '" + new String(Character.toChars(ch)) + "'" : "";
    String action = e.getAction() == KeyEvent.ACTION_DOWN ? "down"
        : e.getAction() == KeyEvent.ACTION_UP ? "up" : "action " + e.getAction();
    return String.format(Locale.ROOT,
        "%s %s %s %s, scan %d, meta 0x%x, device %d %s, sources %s, repeat %d, flags 0x%x%s",
        stamp, via, action, KeyEvent.keyCodeToString(e.getKeyCode()), e.getScanCode(),
        e.getMetaState(), e.getDeviceId(), dev == null ? "(none)" : dev.getName(),
        Probe.sources(e.getSource()), e.getRepeatCount(), e.getFlags(), chText)
        + (chord(e) == null ? "" : ", chord " + chord(e));
  }

  /** The chord in a HIMS key event's scan code, like "space+3-6", or null if it holds none. */
  static String chord(KeyEvent e) {
    // Only HIMS's injected events (the virtual keyboard) carry chords; real keys have real scan codes.
    if (e.getDeviceId() != KeyCharacterMap.VIRTUAL_KEYBOARD) return null;
    return chordFromScan(e.getScanCode());
  }

  /** The chord in a HIMS scan code, like "space+3-6", or null if it holds none. */
  static String chordFromScan(int scan) {
    if (scan <= 0 || (scan & ~ALL_CHORD_BITS) != 0) return null;
    StringBuilder dots = new StringBuilder();
    for (int dot = 0; dot < CHORD_BITS.length; dot++) {
      if ((scan & CHORD_BITS[dot]) != 0) {
        if (dots.length() > 0) dots.append('-');
        dots.append(dot + 1);
      }
    }
    boolean space = (scan & SPACE_BIT) != 0;
    if (dots.length() == 0) return space ? "space" : null;
    return (space ? "space+" : "dots ") + dots;
  }

  /** "space+3-6" becomes "space dots 3 6", for speaking. */
  private static String spokenChord(String chord) {
    return chord.replace("space+", "space dots ").replace('-', ' ');
  }

  // Screen reader actions on the test area, by number.
  static String actionName(int action) {
    switch (action) {
      case AccessibilityNodeInfo.ACTION_FOCUS: return "focus";
      case AccessibilityNodeInfo.ACTION_CLEAR_FOCUS: return "clear focus";
      case AccessibilityNodeInfo.ACTION_SELECT: return "select";
      case AccessibilityNodeInfo.ACTION_CLICK: return "click";
      case AccessibilityNodeInfo.ACTION_LONG_CLICK: return "long click";
      case AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS: return "accessibility focus";
      case AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS: return "clear accessibility focus";
      case AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY: return "next by granularity";
      case AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY: return "previous by granularity";
      case AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT: return "next element";
      case AccessibilityNodeInfo.ACTION_PREVIOUS_HTML_ELEMENT: return "previous element";
      case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD: return "scroll forward";
      case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD: return "scroll backward";
      case AccessibilityNodeInfo.ACTION_COPY: return "copy";
      case AccessibilityNodeInfo.ACTION_PASTE: return "paste";
      case AccessibilityNodeInfo.ACTION_CUT: return "cut";
      case AccessibilityNodeInfo.ACTION_SET_SELECTION: return "set selection";
      case AccessibilityNodeInfo.ACTION_EXPAND: return "expand";
      case AccessibilityNodeInfo.ACTION_COLLAPSE: return "collapse";
      case AccessibilityNodeInfo.ACTION_DISMISS: return "dismiss";
      case AccessibilityNodeInfo.ACTION_SET_TEXT: return "set text";
      default: return "action " + action;
    }
  }

  /** The screen reader acted on the test area instead of passing a key. */
  void logAction(int action, Bundle args) {
    String name = actionName(action);
    String detail = "";
    if (args != null && !args.isEmpty()) {
      StringBuilder sb = new StringBuilder();
      for (String key : args.keySet()) {
        sb.append(sb.length() == 0 ? " (" : ", ").append(key.replace("ACTION_ARGUMENT_", ""))
            .append('=').append(args.get(key));
      }
      detail = sb.append(')').toString();
    }
    mark(stamp() + " screen reader action " + name + detail);
    // Focus moving onto the test area isn't a key: don't count it as an answer.
    if (action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
        || action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS
        || action == AccessibilityNodeInfo.ACTION_FOCUS) {
      return;
    }
    String brief = "screen reader " + name;
    if (coach != null && coach.isRunning()) {
      coach.onEvent(brief);
    } else if (speakKeys) {
      say(brief, "key");
    }
  }

  /** "DPAD UP" from KEYCODE_DPAD_UP, for speaking. */
  static String keyName(int keyCode) {
    String name = KeyEvent.keyCodeToString(keyCode);
    if (name.startsWith("KEYCODE_")) name = name.substring(8);
    return name.replace('_', ' ').toLowerCase(Locale.ROOT);
  }

  // ---- The braille listener (mode 3) ----

  private void startListener() {
    mark("Registering the raw braille listener with han_brailleinput.");
    main.postDelayed(listenLimit, guided ? LISTEN_MAX_MS : LISTEN_FREE_MS);
    new Thread(
            () -> {
              try {
                HanServices.Listener l =
                    HanServices.Listener.register(
                        getApplicationContext(),
                        main,
                        this::onBrailleEvent,
                        line -> main.post(() -> mark(line)));
                main.post(
                    () -> {
                      if (handedOver || isFinishing()) {
                        // The test ended while registering: take it straight back off.
                        new Thread(l::close, "listener-close").start();
                        return;
                      }
                      listener = l;
                      mark("Listener registered.");
                    });
              } catch (Exception e) {
                String why = HanServices.rootCause(e).toString();
                String message = e.getMessage() == null ? why : e.getMessage();
                main.post(
                    () -> {
                      mark("Listener not registered: " + message);
                      if (!guided) say("The braille listener couldn't start. " + message, "listener");
                    });
              }
            },
            "listener-register")
        .start();
  }

  private void stopListener() {
    main.removeCallbacks(listenLimit);
    HanServices.Listener l = listener;
    listener = null;
    if (l != null) {
      mark(stamp() + " removing the listener");
      // A binder call: keep it off the main thread.
      new Thread(l::close, "listener-close").start();
    }
  }

  // ---- Keys and ending ----

  @Override
  public boolean dispatchKeyEvent(KeyEvent e) {
    logKey(e, "key");
    // Back twice ends a free test. A guided test ends by itself, and Back is one of its prompts.
    if (!guided && e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
      long now = SystemClock.uptimeMillis();
      if (now - lastBackUpMs < DOUBLE_BACK_MS) {
        end();
      } else {
        lastBackUpMs = now;
      }
    }
    // Swallow everything, so no key changes anything during the test.
    return true;
  }

  private void end() {
    if (handedOver) return;
    handOver();
    finish();
  }

  private void handOver() {
    if (handedOver) return;
    handedOver = true;
    if (coach != null) coach.stop();
    stopListener();
    closeKeyboardConnection();
    Results.put("bs6-keytest" + (mode + 1) + (guided ? "-guided" : ""), log);
  }

  /**
   * Ends the keyboard session properly in modes 1 and 2: the test area stops being an editor, the
   * keyboard is told to start over (with nothing to connect to) and is hidden. Without this the
   * HIMS braille keyboard could be left in the raw mode the test asked for.
   */
  private void closeKeyboardConnection() {
    if (probeView == null || !probeView.editor) return;
    probeView.editor = false;
    InputMethodManager imm = getSystemService(InputMethodManager.class);
    if (imm == null) return;
    try {
      imm.restartInput(probeView);
      imm.hideSoftInputFromWindow(probeView.getWindowToken(), 0);
    } catch (RuntimeException e) {
      // The window is already gone; Android ends the session itself.
    }
    mark(stamp() + " keyboard connection closed");
  }

  @Override
  protected void onStop() {
    super.onStop();
    if (handedOver || isFinishing()) return;
    if (mode == MODE_LISTENER) {
      // Never leave the braille listener registered while the test isn't on screen.
      mark(stamp() + " the test was left, so it ended and the listener was removed");
      end();
      return;
    }
    // A key opened something else, or Home: pause, and carry on when the user comes back.
    awaySince = SystemClock.uptimeMillis();
    mark(stamp() + " the test was left (a key opened something else, or Home); paused");
    if (coach != null) coach.pause();
  }

  @Override
  protected void onRestart() {
    super.onRestart();
    if (handedOver || awaySince == 0) return;
    long away = SystemClock.uptimeMillis() - awaySince;
    awaySince = 0;
    mark(stamp() + String.format(Locale.ROOT, " back in the test after %.1f s", away / 1000.0));
    if (away > AWAY_MAX_MS) {
      mark("Away for more than ten minutes, so the test ended.");
      end();
    } else if (coach != null && coach.isRunning()) {
      coach.resume();
    } else {
      say("Welcome back. The key test carries on.", "back");
    }
  }

  @Override
  protected void onDestroy() {
    handOver();
    main.removeCallbacksAndMessages(null);
    if (tts != null) tts.shutdown();
    super.onDestroy();
  }

  /** A focusable surface that, in modes 1 and 2, opens a keyboard connection and logs it. */
  private static final class ProbeView extends View {
    private final KeyTestActivity owner;
    private final int mode;
    // Whether the test area offers a keyboard connection; false once the test ends.
    boolean editor;

    ProbeView(KeyTestActivity owner, int mode, boolean guided) {
      super(owner);
      this.owner = owner;
      this.mode = mode;
      this.editor = mode == 1 || mode == 2;
      setFocusable(true);
      setFocusableInTouchMode(true);
      setBackgroundColor(Color.rgb(20, 40, 60));
      setContentDescription("Key test area, " + MODE_NAMES[mode] + ". "
          + (guided ? "Follow the spoken prompts." : "Press keys and chords. Press back twice quickly to finish."));
    }

    @Override
    public boolean onCheckIsTextEditor() {
      return editor;
    }

    // Offer the actions a screen reader sends for Enter, long press and scrolling, so the test
    // area receives and logs them instead of the screen reader having nowhere to send them.
    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
      super.onInitializeAccessibilityNodeInfo(info);
      info.setClickable(true);
      info.setLongClickable(true);
      info.setScrollable(true);
      info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
      info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
      info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
      info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle args) {
      owner.logAction(action, args);
      switch (action) {
        case AccessibilityNodeInfo.ACTION_CLICK:
        case AccessibilityNodeInfo.ACTION_LONG_CLICK:
        case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD:
        case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD:
          return true; // logged; nothing else to do
        default:
          return super.performAccessibilityAction(action, args);
      }
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
      if (!editor) return null;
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
      owner.logIme("setComposingText " + quote(text), "composing " + text);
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
      owner.logIme("performContextMenuAction " + id, "menu action");
      return true;
    }

    @Override
    public boolean performPrivateCommand(String action, Bundle data) {
      owner.logIme("performPrivateCommand " + action, "private command");
      return true;
    }

    @Override
    public void closeConnection() {
      owner.logIme("closeConnection", null);
      super.closeConnection();
    }

    @Override
    public boolean setSelection(int start, int end) {
      owner.logIme("setSelection " + start + ", " + end, null);
      return true;
    }
  }
}
