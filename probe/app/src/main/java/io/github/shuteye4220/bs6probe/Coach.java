package io.github.shuteye4220.bs6probe;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Talks the user through a key test: speaks one prompt at a time ("3 of 20. Space with dot 1."),
 * waits for whatever arrives, says what it got, and moves on. If nothing arrives the prompt is
 * skipped after a pause, so a key the device doesn't have, or a press the system keeps, never
 * holds the test up. Everything runs on the main thread.
 */
final class Coach {
  /** One thing to press: how it's spoken, and a short label for the log. */
  static final class Prompt {
    final String spoken;
    final String label;

    Prompt(String spoken, String label) {
      this.spoken = spoken;
      this.label = label;
    }
  }

  /** What a prompt produced: for the log, and to say back. */
  static final class Result {
    final String log;
    final String spoken;

    Result(String log, String spoken) {
      this.log = log;
      this.spoken = spoken;
    }
  }

  interface Host {
    /** Speaks text, replacing anything being spoken. Returns false if there's no speech. */
    boolean say(String text, String utteranceId);

    /** Adds a line to the log. */
    void mark(String line);

    /** All prompts are done; results has one line per prompt. */
    void onCoachFinished(List<String> results);

    /**
     * What prompt number index produced, in the host's own words; null for the guide's. left is
     * true if the user was taken out of the test.
     */
    default Result describeResult(int index, boolean left) {
      return null;
    }
  }

  private static final String MAY_LEAVE =
      "This one may open a BrailleSense menu. If it does, come back with Escape or Back and the"
          + " test carries on. Press ";

  // Every chord and key in the standard routine, roughly from most to least important for games.
  static final List<Prompt> KEY_PROMPTS =
      Collections.unmodifiableList(
          Arrays.asList(
              new Prompt("Space on its own", "Space"),
              new Prompt("Enter, which is dot 8", "Enter (dot 8)"),
              new Prompt("Backspace, which is dot 7", "Backspace (dot 7)"),
              new Prompt("Space with dot 1", "Space+1"),
              new Prompt("Space with dot 4", "Space+4"),
              new Prompt("Space with dot 3", "Space+3"),
              new Prompt("Space with dot 6", "Space+6"),
              // Holding: do keys repeat while held? Games that move while an arrow is held need it.
              new Prompt(
                  "Now a hold. Hold Space with dot 4 down for about two seconds, then let go",
                  "Hold Space+4 (2 s)"),
              new Prompt(
                  "Hold dot 1, the letter a, down for about two seconds, then let go",
                  "Hold a (2 s)"),
              new Prompt(
                  "Hold the space bar on its own down for about two seconds, then let go",
                  "Hold Space (2 s)"),
              new Prompt("Space with dots 1 and 2", "Space+1-2"),
              new Prompt("Space with dots 1 and 5, the letter e", "Space+1-5 (e)"),
              new Prompt("Space with dots 4 and 5, which is Tab", "Space+4-5 (Tab)"),
              new Prompt("Space with dots 1 2 3", "Space+1-2-3"),
              new Prompt("Space with dots 4 5 6", "Space+4-5-6"),
              new Prompt("Space with dots 1 3", "Space+1-3"),
              new Prompt("Space with dots 3 6", "Space+3-6"),
              new Prompt("dots 7 and 8 together", "7-8"),
              new Prompt("the letter a, dot 1", "a (dot 1)"),
              new Prompt("the letter l, dots 1 2 3", "l (dots 1-2-3)"),
              new Prompt("the number 1, if your BrailleSense has a way to type it", "1"),
              new Prompt("Space with dot 8", "Space+8"),
              new Prompt("Space with dot 7", "Space+7"),
              // Keys that may open a BrailleSense menu go last. Leaving pauses the test.
              new Prompt("the key just left of the space bar", "Key left of Space"),
              new Prompt("the key just right of the space bar", "Key right of Space"),
              new Prompt("the left panning button, at the left end of the display", "Pan left"),
              new Prompt("the right panning button, at the right end of the display", "Pan right"),
              new Prompt(MAY_LEAVE + "the second function key, F2", "F2"),
              new Prompt(MAY_LEAVE + "the third function key, F3, which is Tab", "F3 (Tab)"),
              new Prompt(MAY_LEAVE + "the fourth function key, F4", "F4"),
              // F1 opens a BrailleSense menu, which ends key test 4, so it comes very last.
              new Prompt(MAY_LEAVE + "the first function key, F1", "F1")));

  // The raw braille listener runs the full routine too, to see which keys it catches that never
  // reach apps (Tab, the keys beside the space bar, the panning buttons).
  static final List<Prompt> LISTENER_PROMPTS = KEY_PROMPTS;

  static final String GUIDE_INTRO =
      "Guided key test. I'll ask for one key or chord at a time. Press it once, then wait. If"
          + " your BrailleSense doesn't have that key, just wait and I'll move on. Wait for each"
          + " prompt to finish before pressing: presses while I'm talking aren't counted. Home"
          + " pauses the test; come back to carry on.";

  private static final long WAIT_MS = 7000; // after a prompt is spoken, with nothing pressed
  private static final long QUIET_MS = 1300; // after the last event, before moving on
  private static final long NO_SPEECH_START_MS = 2000; // stand-in for speaking time
  private static final long SPEECH_MAX_MS = 20000; // in case the engine never says it's done

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Host host;
  private final List<Prompt> prompts;
  private final String outro;
  private final List<String> results = new ArrayList<>();
  private final Runnable advance = this::advance;
  private int index = -1;
  private int eventCount;
  private long firstEventMs; // when the first counted event of this prompt arrived
  private long lastEventMs;
  private String firstThing;
  private boolean finished;
  private boolean speaking; // the current prompt is still being spoken
  private boolean paused; // the user left the test, for example by a key that opened a menu

  Coach(Host host, List<Prompt> prompts) {
    this(host, prompts, "That's all. The test is done.");
  }

  Coach(Host host, List<Prompt> prompts, String outro) {
    this.host = host;
    this.prompts = prompts;
    this.outro = outro;
  }

  void start(String intro) {
    next(intro + " ");
  }

  boolean isRunning() {
    return index >= 0 && !finished;
  }

  /** Whether a prompt has been spoken and is waiting for a press; {@link #index} says which. */
  boolean isListening() {
    return isRunning() && !paused && !speaking && index < prompts.size();
  }

  int index() {
    return index;
  }

  /** Something arrived. brief is a few words to say back, or null for e.g. a key release. */
  void onEvent(String brief) {
    if (!isRunning() || paused || index >= prompts.size()) return;
    if (speaking) {
      // Most likely a late or repeated press for the previous prompt: don't let it count here.
      if (brief != null) host.mark("(not counted: arrived before the prompt finished)");
      return;
    }
    long now = SystemClock.uptimeMillis();
    if (eventCount == 0) firstEventMs = now;
    lastEventMs = now;
    eventCount++;
    if (firstThing == null && brief != null) firstThing = brief;
    handler.removeCallbacks(advance);
    handler.postDelayed(advance, QUIET_MS);
  }

  /** The speech engine finished an utterance. */
  void onSpeechDone(String utteranceId) {
    if (!isRunning() || paused || !speaking || !("prompt" + index).equals(utteranceId)) return;
    speaking = false;
    // Start the wait only once the prompt has been heard, unless a press already came.
    if (eventCount == 0) {
      handler.removeCallbacks(advance);
      handler.postDelayed(advance, WAIT_MS);
    }
  }

  void stop() {
    finished = true;
    handler.removeCallbacksAndMessages(null);
  }

  /** The user left the test (a key opened something else, or Home). */
  void pause() {
    if (!isRunning() || paused) return;
    paused = true;
    handler.removeCallbacksAndMessages(null);
  }

  /** The user came back: the current prompt is recorded as having left, and the next starts. */
  void resume() {
    if (!isRunning() || !paused) return;
    paused = false;
    String what = firstThing == null ? "" : firstThing + ", then ";
    Result own = host.describeResult(index, true);
    String result = own != null ? own.log : what + "left the test (opened something else)";
    results.add(prompts.get(index).label + ": " + result);
    host.mark("Result: " + result);
    next("Welcome back. That key took you out of the test. ");
  }

  private void next(String prefix) {
    index++;
    if (index >= prompts.size()) {
      finished = true;
      handler.removeCallbacksAndMessages(null);
      host.say(prefix + outro, "done");
      host.onCoachFinished(new ArrayList<>(results));
      return;
    }
    Prompt p = prompts.get(index);
    eventCount = 0;
    firstThing = null;
    speaking = true;
    host.mark("-- Prompt " + (index + 1) + " of " + prompts.size() + ": " + p.label + " --");
    String id = "prompt" + index;
    if (!host.say(prefix + (index + 1) + " of " + prompts.size() + ". " + p.spoken + ".", id)) {
      // No speech: give the user a moment, then start listening.
      handler.postDelayed(() -> onSpeechDone(id), NO_SPEECH_START_MS);
    } else {
      handler.postDelayed(() -> onSpeechDone(id), SPEECH_MAX_MS);
    }
  }

  private void advance() {
    if (!isRunning() || paused) return;
    String result;
    String spoken;
    if (firstThing != null) {
      // How long events kept coming shows whether a held key repeats.
      result =
          firstThing
              + (eventCount > 2
                  ? String.format(
                      java.util.Locale.ROOT,
                      " (%d events over %.1f s)",
                      eventCount,
                      (lastEventMs - firstEventMs) / 1000.0)
                  : "");
      spoken = "Got " + firstThing + ". ";
    } else if (eventCount > 0) {
      result = "only key releases or unreadable events (" + eventCount + ")";
      spoken = "Got something I couldn't name. ";
    } else {
      result = "nothing arrived";
      spoken = "Nothing arrived. ";
    }
    Result own = host.describeResult(index, false);
    if (own != null) {
      result = own.log;
      spoken = own.spoken;
    }
    results.add(prompts.get(index).label + ": " + result);
    host.mark("Result: " + result);
    next(spoken);
  }
}
