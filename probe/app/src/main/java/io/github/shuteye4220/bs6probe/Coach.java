package io.github.shuteye4220.bs6probe;

import android.os.Handler;
import android.os.Looper;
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

  interface Host {
    /** Speaks text, replacing anything being spoken. Returns false if there's no speech. */
    boolean say(String text, String utteranceId);

    /** Adds a line to the log. */
    void mark(String line);

    /** All prompts are done; results has one line per prompt. */
    void onCoachFinished(List<String> results);
  }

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
              new Prompt("Space with dots 1 and 2", "Space+1-2"),
              new Prompt("Space with dots 1 and 5, the letter e", "Space+1-5 (e)"),
              new Prompt("Space with dots 4 and 5", "Space+4-5"),
              new Prompt("Space with dots 1 2 3", "Space+1-2-3"),
              new Prompt("Space with dots 4 5 6", "Space+4-5-6"),
              new Prompt("Space with dots 1 3", "Space+1-3"),
              new Prompt("Space with dots 3 6", "Space+3-6"),
              new Prompt("dots 7 and 8 together", "7-8"),
              new Prompt("the letter a, dot 1", "a (dot 1)"),
              new Prompt("the letter l, dots 1 2 3", "l (dots 1-2-3)"),
              new Prompt("the number 1, if your BrailleSense has a way to type it", "1"),
              new Prompt("the first function key, F1", "F1"),
              new Prompt("the second function key, F2", "F2"),
              new Prompt("the third function key, F3", "F3"),
              new Prompt("the fourth function key, F4", "F4"),
              new Prompt("the left scroll key", "Scroll left"),
              new Prompt("the right scroll key", "Scroll right")));

  // A shorter set for the raw braille listener, which must stay short.
  static final List<Prompt> LISTENER_PROMPTS =
      Collections.unmodifiableList(
          Arrays.asList(
              new Prompt("Space on its own", "Space"),
              new Prompt("dot 1 on its own, the letter a", "dot 1 (a)"),
              new Prompt("dot 8, Enter", "dot 8"),
              new Prompt("dot 7, Backspace", "dot 7"),
              new Prompt("Space with dot 1", "Space+1"),
              new Prompt("Space with dot 4", "Space+4"),
              new Prompt("all eight dots together", "dots 1-8"),
              new Prompt("the first function key, F1", "F1"),
              new Prompt("the left scroll key", "Scroll left")));

  static final String GUIDE_INTRO =
      "Guided key test. I'll ask for one key or chord at a time. Press it once, then wait. If"
          + " your BrailleSense doesn't have that key, just wait and I'll move on. Home ends the"
          + " test early.";

  private static final long WAIT_MS = 7000; // after a prompt is spoken, with nothing pressed
  private static final long QUIET_MS = 1300; // after the last event, before moving on
  private static final long NO_SPEECH_START_MS = 2000; // stand-in for speaking time

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Host host;
  private final List<Prompt> prompts;
  private final List<String> results = new ArrayList<>();
  private final Runnable advance = this::advance;
  private int index = -1;
  private int eventCount;
  private String firstThing;
  private boolean finished;

  Coach(Host host, List<Prompt> prompts) {
    this.host = host;
    this.prompts = prompts;
  }

  void start(String intro) {
    next(intro + " ");
  }

  boolean isRunning() {
    return index >= 0 && !finished;
  }

  /** Something arrived. brief is a few words to say back, or null for e.g. a key release. */
  void onEvent(String brief) {
    if (!isRunning() || index >= prompts.size()) return;
    eventCount++;
    if (firstThing == null && brief != null) firstThing = brief;
    handler.removeCallbacks(advance);
    handler.postDelayed(advance, QUIET_MS);
  }

  /** The speech engine finished an utterance. */
  void onSpeechDone(String utteranceId) {
    if (!isRunning() || !("prompt" + index).equals(utteranceId)) return;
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

  private void next(String prefix) {
    index++;
    if (index >= prompts.size()) {
      finished = true;
      handler.removeCallbacksAndMessages(null);
      host.say(prefix + "That's all. The test is done.", "done");
      host.onCoachFinished(new ArrayList<>(results));
      return;
    }
    Prompt p = prompts.get(index);
    eventCount = 0;
    firstThing = null;
    host.mark("-- Prompt " + (index + 1) + " of " + prompts.size() + ": " + p.label + " --");
    String id = "prompt" + index;
    if (!host.say(prefix + (index + 1) + " of " + prompts.size() + ". " + p.spoken + ".", id)) {
      handler.postDelayed(() -> onSpeechDone(id), NO_SPEECH_START_MS);
    }
  }

  private void advance() {
    if (!isRunning()) return;
    String result;
    String spoken;
    if (firstThing != null) {
      result = firstThing + (eventCount > 2 ? " (" + eventCount + " events)" : "");
      spoken = "Got " + firstThing + ". ";
    } else if (eventCount > 0) {
      result = "only key releases or unreadable events (" + eventCount + ")";
      spoken = "Got something I couldn't name. ";
    } else {
      result = "nothing arrived";
      spoken = "Nothing arrived. ";
    }
    results.add(prompts.get(index).label + ": " + result);
    host.mark("Result: " + result);
    next(spoken);
  }
}
