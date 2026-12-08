package io.github.shuteye4220.bs6probe;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The package name test: does HIMS's screen reader leave the braille keys alone in an app whose
 * package name starts with com.extra.han? On the BrailleSense 7 it's reported to
 * (github.com/emassey0135/braillesense-sdk). The probe is built twice, once under its own name and
 * once as com.extra.han.bs6probe, and this same test runs in both, so any difference between the
 * two reports comes from the name.
 *
 * <p>Three parts, all spoken by the probe itself, since in the renamed app the screen reader may
 * say nothing:
 *
 * <ol>
 *   <li>the key callback answers "not handled", as VoxDeck's BrailleSense mode does now;
 *   <li>the same keys with the callback answering "handled", which may stop the screen reader acting
 *       on them without any renaming;
 *   <li>no callback, three ordinary buttons: do menus still work with the screen reader?
 * </ol>
 *
 * <p>Safety: the callback is registered only while this screen is in front with window focus. It
 * answers "handled" only in part 2, only for dots and Space, never for the function keys or HIMS's
 * close-app chord, and never past {@link #PART_MAX_MS}; that is checked against the clock as each
 * key arrives, so it holds even if the rest of the app is stuck.
 */
public class NameTestActivity extends Activity
    implements TextToSpeech.OnInitListener, Coach.Host {
  static final String HIMS_PREFIX = "com.extra.han.";

  private static final int LISTEN = 0;
  private static final int TAKE = 1;
  private static final int MENU = 2;
  private static final String[] PART_NAMES = {
    "Part 1, keys answered \"not handled\", as VoxDeck does now",
    "Part 2, keys answered \"handled\"",
    "Part 3, ordinary buttons with no key callback",
  };

  private static final int TYPE_KEY = -1; // the callback's type for a key press
  private static final int CLOSE_APP_CHORD = 0x1B400; // Space+1-3-5-6
  private static final long PART_MAX_MS = 4 * 60_000;
  private static final long AWAY_MAX_MS = 2 * 60_000;
  private static final long BETWEEN_PARTS_MS = 2000;
  private static final long GOODBYE_MAX_MS = 30_000;
  private static final long TRIPLE_BACK_MS = 3000;
  private static final int MAX_LINES = 3000;

  private static final List<Coach.Prompt> KEYS =
      Collections.unmodifiableList(
          Arrays.asList(
              new Coach.Prompt("Space with dot 4", "Down (Space+4)"),
              new Coach.Prompt("Space with dot 1", "Up (Space+1)"),
              new Coach.Prompt("Space with dot 3", "Left (Space+3)"),
              new Coach.Prompt("Space with dot 6", "Right (Space+6)"),
              new Coach.Prompt("Enter, dot 8", "Enter (dot 8)"),
              new Coach.Prompt("Backspace, dot 7", "Backspace (dot 7)"),
              new Coach.Prompt("Space with dots 4 5", "Tab (Space+4-5)"),
              new Coach.Prompt("Space with dots 1 5", "Escape (Space+1-5)"),
              new Coach.Prompt("the letter a, dot 1", "a (dot 1)"),
              new Coach.Prompt("Space on its own", "Space")));

  private static final List<Coach.Prompt> MENU_KEYS =
      Collections.unmodifiableList(
          Arrays.asList(
              new Coach.Prompt("Space with dot 4, to move", "Move (Space+4)"),
              new Coach.Prompt("Space with dot 4 again", "Move again (Space+4)"),
              new Coach.Prompt("Enter, dot 8, to press a button", "Press (dot 8)")));

  /** What one prompt produced. */
  private static final class Tally {
    int heard; // times the callback reported a key
    int keyCode; // the first Android key that arrived; 0 if none
    boolean left;
    final Set<String> reader = new LinkedHashSet<>(); // what the screen reader did
    final Set<String> ui = new LinkedHashSet<>(); // what ordinary Android did with a key
  }

  private final Handler main = new Handler(Looper.getMainLooper());
  // Calls to the input service, off the main thread and in order.
  private final ExecutorService binder =
      Executors.newSingleThreadExecutor(r -> new Thread(r, "name-test-binder"));
  private HanServices.Listener listener; // used on the binder thread only

  // Until when (uptime) the callback may answer "handled"; 0 for not at all. Read as keys arrive.
  private volatile long takeUntil;

  private final List<String> log = new ArrayList<>();
  private final Tally[][] tallies = new Tally[PART_NAMES.length][];
  private int headerEnd;
  private long startMs;
  private TextToSpeech tts;
  private boolean ttsReady;
  private Coach coach;
  private int part = -1;
  private int pendingPart = -1; // to start once this screen is in front
  private boolean resumed;
  private boolean focused;
  private boolean active; // in front, with window focus
  private boolean ended;
  private int backs;
  private long firstBackMs;

  private final Runnable startPending = this::startPending;
  private final Runnable leave = this::finish;
  private final Runnable partLimit =
      () -> {
        mark("This part took too long, so the test ended.");
        end("The test took too long, so it stopped. ");
      };
  private final Runnable awayLimit =
      () -> {
        mark("Away too long, so the test ended.");
        end("");
      };

  private boolean isRenamed() {
    return getPackageName().startsWith(HIMS_PREFIX);
  }

  // ---- Coming and going ----

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    startMs = SystemClock.uptimeMillis();
    log.add("== Package name test in " + getPackageName() + " ==");
    log.add("This app " + (isRenamed() ? "HAS" : "does NOT have") + " a name starting " + HIMS_PREFIX);
    KeyTestActivity.addEnvironment(this, log);
    headerEnd = log.size();
    log.add("== Events: seconds from start, how it arrived, details ==");

    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    LinearLayout layout = new LinearLayout(this);
    layout.setOrientation(LinearLayout.VERTICAL);
    for (int i = 1; i <= 3; i++) {
      layout.addView(
          new TestButton(this, "Test button " + i),
          new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
    }
    setContentView(layout);
    tts = new TextToSpeech(this, this);
  }

  @Override
  public void onInit(int status) {
    // May be called from inside the constructor, before tts is set.
    main.post(() -> speechReady(status));
  }

  private void speechReady(int status) {
    if (ended || isFinishing()) return;
    ttsReady = status == TextToSpeech.SUCCESS;
    if (!ttsReady) {
      // Without speech there are no prompts to follow, in the renamed app least of all.
      mark("Text-to-speech isn't available, so the test couldn't run.");
      end("");
      return;
    }
    tts.setOnUtteranceProgressListener(
        new UtteranceProgressListener() {
          @Override
          public void onStart(String id) {}

          @Override
          public void onDone(String id) {
            main.post(() -> speechDone(id));
          }

          @Override
          public void onError(String id) {
            onDone(id);
          }
        });
    pendingPart = LISTEN;
    startPending();
  }

  private void speechDone(String id) {
    if ("goodbye".equals(id)) finish();
    else if (coach != null) coach.onSpeechDone(id);
  }

  @Override
  protected void onResume() {
    super.onResume();
    resumed = true;
    settle();
  }

  @Override
  protected void onPause() {
    resumed = false;
    settle(); // first, so the keys go back before anything else happens
    super.onPause();
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    focused = hasFocus;
    settle();
  }

  @Override
  protected void onDestroy() {
    end("");
    binder.shutdown(); // still runs the removal already queued
    main.removeCallbacksAndMessages(null);
    if (tts != null) tts.shutdown();
    super.onDestroy();
  }

  /** Runs the test only while this screen is in front and nothing is drawn over it. */
  private void settle() {
    boolean now = resumed && focused && !ended;
    if (now == active) return;
    active = now;
    syncListener();
    if (now) {
      main.removeCallbacks(awayLimit);
      if (pendingPart >= 0) startPending();
      else if (coach != null) coach.resume();
    } else if (!ended) {
      mark(stamp() + " left the test; paused");
      if (coach != null) coach.pause();
      if (tts != null) tts.stop();
      main.postDelayed(awayLimit, AWAY_MAX_MS);
    }
  }

  // ---- The parts ----

  private void startPending() {
    if (!active || !ttsReady || pendingPart < 0) return;
    part = pendingPart;
    pendingPart = -1;
    List<Coach.Prompt> prompts = prompts(part);
    tallies[part] = new Tally[prompts.size()];
    for (int i = 0; i < prompts.size(); i++) tallies[part][i] = new Tally();
    mark("== " + PART_NAMES[part] + " ==");
    main.removeCallbacks(partLimit);
    main.postDelayed(partLimit, PART_MAX_MS);
    syncListener();
    String outro = part == MENU ? "" : "Part " + (part + 1) + " done.";
    coach = new Coach(this, prompts, outro);
    coach.start(intro(part));
  }

  private static List<Coach.Prompt> prompts(int part) {
    return part == MENU ? MENU_KEYS : KEYS;
  }

  private String intro(int part) {
    switch (part) {
      case LISTEN:
        return "Package name test, in the " + (isRenamed() ? "renamed" : "normal") + " app. Three parts,"
            + " about four minutes. Wait for each prompt to finish, press the key once, then wait."
            + " To stop early, press F4 three times quickly. Part 1.";
      case TAKE:
        return "Part 2. The same keys, but this time the probe takes them for itself.";
      default:
        return "Part 3. There are three buttons on the screen. Listen for whether the BrailleSense"
            + " itself reads them, as well as me.";
    }
  }

  @Override
  public void onCoachFinished(List<String> results) {
    main.removeCallbacks(partLimit);
    if (part < MENU) {
      pendingPart = part + 1;
      main.postDelayed(startPending, BETWEEN_PARTS_MS);
    } else {
      end("");
    }
  }

  /** Ends the test once: gives the keys back, writes the report, and says how it went. */
  private void end(String why) {
    if (ended) return;
    ended = true;
    pendingPart = -1;
    if (coach != null) coach.stop();
    active = false;
    syncListener();
    main.removeCallbacks(startPending);
    main.removeCallbacks(partLimit);
    main.removeCallbacks(awayLimit);

    List<String> spoken = new ArrayList<>();
    List<String> summary = new ArrayList<>();
    summarize(summary, spoken);
    log.addAll(headerEnd, summary);

    String prefix = "bs6-nametest-" + (isRenamed() ? "renamed" : "normal");
    String saved;
    if (isRenamed()) {
      // The renamed app has no main screen to hand the report to.
      try {
        saved = "Saved in Downloads as " + Reports.save(this, prefix, log).name + ".";
      } catch (java.io.IOException e) {
        saved = "The report couldn't be saved: " + e.getMessage();
      }
    } else {
      Results.put(prefix, log);
      saved = "";
    }
    boolean speaking = !isFinishing() && resumed
        && say(why + String.join(" ", spoken) + " Test done. " + saved, "goodbye");
    if (speaking) main.postDelayed(leave, GOODBYE_MAX_MS);
    else if (!isFinishing()) finish();
  }

  // ---- What it all means ----

  private void summarize(List<String> out, List<String> spoken) {
    out.add("== Results ==");
    for (int p = 0; p < PART_NAMES.length; p++) {
      out.add(PART_NAMES[p] + ":");
      Tally[] t = tallies[p];
      if (t == null) {
        out.add("  not run");
        continue;
      }
      List<Coach.Prompt> prompts = prompts(p);
      if (p == MENU) {
        boolean reader = false;
        for (Tally one : t) reader |= !one.reader.isEmpty();
        String line = reader
            ? "The screen reader acted on the buttons."
            : "The screen reader did nothing to the buttons that the probe could see.";
        out.add("  " + line);
        spoken.add("Part 3: " + line);
      } else {
        List<String> clean = new ArrayList<>();
        List<String> shared = new ArrayList<>();
        List<String> unheard = new ArrayList<>();
        for (int i = 0; i < t.length; i++) {
          List<String> group = t[i].heard == 0 ? unheard : isClean(p, t[i]) ? clean : shared;
          group.add(prompts.get(i).label);
        }
        String good = p == LISTEN ? "Left alone by the screen reader" : "Taken by the probe alone";
        String bad = p == LISTEN
            ? "Kept or used by the BrailleSense as well"
            : "Still got through to the BrailleSense or Android";
        out.add("  " + good + " (" + clean.size() + " of " + t.length + "): " + names(clean));
        out.add("  " + bad + " (" + shared.size() + "): " + names(shared));
        out.add("  Not heard by the callback (" + unheard.size() + "): " + names(unheard));
        spoken.add("Part " + (p + 1) + ": " + good + ", " + clean.size() + " of " + t.length + " keys.");
      }
      for (int i = 0; i < t.length; i++) {
        out.add("    " + prompts.get(i).label + ": " + describe(p, t[i]));
      }
    }
  }

  private static String names(List<String> labels) {
    return labels.isEmpty() ? "none" : String.join(", ", labels);
  }

  /**
   * Whether a key the callback heard went nowhere it shouldn't. Answered "not handled", a key the
   * screen reader leaves alone goes on to the app as an Android key, so one that doesn't arrive was
   * kept. Answered "handled", it should go nowhere else at all.
   */
  private static boolean isClean(int part, Tally t) {
    if (t.left || !t.reader.isEmpty()) return false;
    return part == LISTEN
        ? t.keyCode != 0 && t.keyCode != KeyEvent.KEYCODE_BACK
        : t.keyCode == 0;
  }

  private static String describe(int part, Tally t) {
    List<String> bits = new ArrayList<>();
    if (part != MENU) {
      bits.add(t.heard == 0 ? "callback heard nothing" : "callback heard it"
          + (t.heard > 1 ? " " + t.heard + " times" : ""));
    }
    bits.add(t.keyCode == 0 ? "no Android key" : "Android key " + KeyTestActivity.keyName(t.keyCode));
    if (!t.reader.isEmpty()) bits.add("screen reader: " + String.join(" and ", t.reader));
    if (!t.ui.isEmpty()) bits.add("Android: " + String.join(" and ", t.ui));
    if (t.left) bits.add("left the test");
    return String.join(", ", bits);
  }

  // ---- Coach.Host ----

  @Override
  public boolean say(String text, String utteranceId) {
    if (tts == null || !ttsReady) return false;
    return tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.SUCCESS;
  }

  @Override
  public void mark(String line) {
    if (log.size() < MAX_LINES) log.add(line);
    else if (log.size() == MAX_LINES) log.add("Stopped logging after " + MAX_LINES + " lines.");
  }

  @Override
  public Coach.Result describeResult(int index, boolean left) {
    Tally t = tallies[part][index];
    t.left |= left;
    boolean any = t.heard > 0 || t.keyCode != 0 || !t.reader.isEmpty() || !t.ui.isEmpty();
    return new Coach.Result(describe(part, t), any ? "Got it. " : "Nothing arrived. ");
  }

  /** The prompt now waiting for a press; null while one is being spoken or the test is paused. */
  private Tally tally() {
    return coach != null && coach.isListening() ? tallies[part][coach.index()] : null;
  }

  private String stamp() {
    return String.format(Locale.ROOT, "+%.3fs", (SystemClock.uptimeMillis() - startMs) / 1000.0);
  }

  // ---- The key callback ----

  /** Registers or removes the callback to match the part and whether this screen is in front. */
  private void syncListener() {
    boolean on = active && (part == LISTEN || part == TAKE);
    takeUntil = on && part == TAKE ? SystemClock.uptimeMillis() + PART_MAX_MS : 0;
    binder.execute(
        () -> {
          try {
            if (on && listener == null) {
              listener =
                  HanServices.Listener.register(
                      getApplicationContext(),
                      main,
                      this::onBrailleEvent,
                      line -> main.post(() -> mark(line)),
                      this::shouldTake);
            } else if (!on && listener != null) {
              listener.close();
              listener = null;
            }
          } catch (Exception e) {
            String message = String.valueOf(e.getMessage());
            main.post(() -> mark("Callback not registered: " + message));
          }
        });
  }

  /** Whether to answer "handled". Runs on a binder thread as each key arrives. */
  private boolean shouldTake(int type, int chord) {
    return SystemClock.uptimeMillis() < takeUntil
        && type == TYPE_KEY
        && chord > 0
        && (chord & ~KeyTestActivity.ALL_CHORD_BITS) == 0 // dots and Space only
        && chord != CLOSE_APP_CHORD;
  }

  private void onBrailleEvent(String event) {
    if (ended) return;
    mark(stamp() + " callback " + event);
    if (!event.startsWith("onResponse(" + TYPE_KEY + ",")) return; // not a key
    Tally t = tally();
    if (t != null) t.heard++;
    if (coach != null) coach.onEvent("braille key");
  }

  // ---- Everything else that can arrive ----

  @Override
  public boolean dispatchKeyEvent(KeyEvent e) {
    if (ended) {
      // Only the closing words are left: Back skips them.
      if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) finish();
      return true;
    }
    mark(KeyTestActivity.describe(e, "key", stamp()));
    boolean press = e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0;
    Tally t = tally();
    if (t != null && press && t.keyCode == 0) t.keyCode = e.getKeyCode();
    if (coach != null) coach.onEvent(press ? "key" : null);
    if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
      if (e.getAction() == KeyEvent.ACTION_UP) countBack();
      return true;
    }
    // Part 3 is an ordinary screen; in the others no key does anything.
    return part != MENU || super.dispatchKeyEvent(e);
  }

  private void countBack() {
    long now = SystemClock.uptimeMillis();
    if (backs == 0 || now - firstBackMs > TRIPLE_BACK_MS) {
      backs = 0;
      firstBackMs = now;
    }
    if (++backs >= 3) {
      mark(stamp() + " Back three times: stopped early");
      end("Stopped. ");
    }
  }

  @Override
  public boolean dispatchTouchEvent(MotionEvent e) {
    if (ended) return true;
    // A screen reader can press things by faking a touch.
    if (e.getAction() == MotionEvent.ACTION_DOWN) onReader("tapped the screen");
    return true;
  }

  private void onReader(String what) {
    if (ended) return;
    mark(stamp() + " screen reader " + what);
    Tally t = tally();
    if (t != null) t.reader.add(what);
    if (coach != null) coach.onEvent("screen reader");
  }

  private void onUi(String what) {
    if (ended) return;
    mark(stamp() + " Android " + what);
    Tally t = tally();
    if (t != null) t.ui.add(what);
  }

  /** A button that records what the screen reader does to it. */
  private static final class TestButton extends Button {
    private final NameTestActivity owner;
    private final String name;

    TestButton(Context context, String name) {
      super(context);
      this.owner = (NameTestActivity) context;
      this.name = name.toLowerCase(Locale.ROOT);
      setText(name);
      setOnClickListener(v -> owner.onUi("pressed " + this.name));
      setOnFocusChangeListener(
          (v, has) -> {
            if (has) owner.onUi("focused " + this.name);
          });
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle args) {
      switch (action) {
        case AccessibilityNodeInfo.ACTION_CLEAR_FOCUS:
        case AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS:
          break; // the other half of a move
        default:
          owner.onReader(KeyTestActivity.actionName(action) + " on " + name);
      }
      // Recorded; pressing does nothing more.
      if (action == AccessibilityNodeInfo.ACTION_CLICK) return true;
      return super.performAccessibilityAction(action, args);
    }
  }
}
