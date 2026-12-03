package io.github.shuteye4220.bs6probe;

import java.util.ArrayList;
import java.util.List;

/**
 * Hands a finished test's log to the main screen, which shows, saves and shares it. Used only on
 * the main thread.
 */
final class Results {
  private static List<String> lines;
  private static String name;

  private Results() {}

  static void put(String reportName, List<String> log) {
    name = reportName;
    lines = new ArrayList<>(log);
  }

  /** The waiting log, once; null if there is none. */
  static List<String> take() {
    List<String> result = lines;
    lines = null;
    return result;
  }

  /** The name of the log last put, for its file name. */
  static String name() {
    return name;
  }
}
