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
  private static final long LISTEN_MAX_MS = 150_000; // guided listener prompts take about 100 s
  private static final long LISTEN_FREE_MS = 45_000; // listener without the guide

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
    AccessibilityManager am = getSystemService(AccessibilityManager.class);
    if (am != null) {
      for (AccessibilityServiceInfo info :
          am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
        boolean filters = (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0;
        log.add("Accessibility service on: " + info.getId()
            + (filters ? ", can intercept key presses" : ""));
      }
    }
    log.add("Current keyboard: "
        + Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD));
    headerEnd = log.size();
    log.add("== Events: seconds from start, how it arrived, details ==");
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
    mark(describe(e, via));
    boolean press = e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0;
    if (coach != null && coach.isRunning()) {
      coach.onEvent(press ? keyName(e.getKeyCode()) : null);
    } else if (press && speakKeys) {
      say(keyName(e.getKeyCode()), "key");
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
    if (coach != null && coach.isRunning()) {
      coach.onEvent("a braille event");
    } else if (speakKeys) {
      say("braille", "key");
    }
  }

  private String describe(KeyEvent e, String via) {
    InputDevice dev = e.getDevice();
    int ch = e.getUnicodeChar();
    String chText = ch > 0 && !Character.isISOControl(ch)
        ? " char '" + new String(Character.toChars(ch)) + "'" : "";
    String action = e.getAction() == KeyEvent.ACTION_DOWN ? "down"
        : e.getAction() == KeyEvent.ACTION_UP ? "up" : "action " + e.getAction();
    return String.format(Locale.ROOT,
        "%s %s %s %s, scan %d, meta 0x%x, device %d %s, sources %s, repeat %d, flags 0x%x%s",
        stamp(), via, action, KeyEvent.keyCodeToString(e.getKeyCode()), e.getScanCode(),
        e.getMetaState(), e.getDeviceId(), dev == null ? "(none)" : dev.getName(),
        Probe.sources(e.getSource()), e.getRepeatCount(), e.getFlags(), chText);
  }

  /** "DPAD UP" from KEYCODE_DPAD_UP, for speaking. */
  private static String keyName(int keyCode) {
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
    Results.put("bs6-keytest" + (mode + 1) + (guided ? "-guided" : ""), log);
  }

  @Override
  protected void onStop() {
    super.onStop();
    // Left with Home or the screen went off: keep what was logged and end the test.
    if (!handedOver) {
      mark(stamp() + " the test was left (Home or screen off), so it ended early");
      handOver();
      finish();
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

    ProbeView(KeyTestActivity owner, int mode, boolean guided) {
      super(owner);
      this.owner = owner;
      this.mode = mode;
      setFocusable(true);
      setFocusableInTouchMode(true);
      setBackgroundColor(Color.rgb(20, 40, 60));
      setContentDescription("Key test area, " + MODE_NAMES[mode] + ". "
          + (guided ? "Follow the spoken prompts." : "Press keys and chords. Press back twice quickly to finish."));
    }

    @Override
    public boolean onCheckIsTextEditor() {
      return mode == 1 || mode == 2;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
      if (mode != 1 && mode != 2) return null;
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
    public boolean setSelection(int start, int end) {
      owner.logIme("setSelection " + start + ", " + end, null);
      return true;
    }
  }
}
