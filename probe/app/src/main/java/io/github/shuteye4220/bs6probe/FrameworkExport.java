package io.github.shuteye4220.bs6probe;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Finds the system framework code that holds HIMS's han_ service interfaces and saves a copy of
 * just those parts to Downloads, for reading their method lists and numbers off the device.
 *
 * <p>On the BS6 mini the interfaces are part of the system framework rather than any app, and
 * Android hides their non-public parts from apps at run time. The files themselves are ordinary
 * system files that every app can read (apps load the framework from them), so this only reads
 * them: from a jar, only the dex files that mention com/jawon/han are copied; a compiled .vdex
 * or .odex file that mentions it is copied whole. Nothing on the device is changed.
 */
final class FrameworkExport {
  private FrameworkExport() {}

  private static final byte[] NEEDLE = "Lcom/jawon/han/".getBytes(StandardCharsets.US_ASCII);
  private static final String PROBE_CLASS = "com.jawon.han.input.IHanBrailleInputService";
  private static final Pattern DEX_ENTRY = Pattern.compile("classes\\d*\\.dex");
  private static final String[] DIRS = {
    "/system/framework", "/system/framework/arm64", "/system/framework/oat/arm64",
    "/system/framework/arm", "/system_ext/framework", "/system_ext/framework/oat/arm64",
    "/product/framework", "/vendor/framework",
  };
  private static final String[] ENV_PATHS = {
    "BOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "DEX2OATBOOTCLASSPATH",
  };
  private static final long MAX_COPY_BYTES = 120L * 1024 * 1024; // per file, a sanity limit

  /** A file, or a dex inside a jar, that mentions HIMS's classes. */
  private static final class Match {
    final File file;
    final String entry; // null for a whole file

    Match(File file, String entry) {
      this.file = file;
      this.entry = entry;
    }

    String name() {
      String base = file.getPath().substring(1).replace('/', '_');
      return entry == null ? base : base + "!" + entry;
    }
  }

  /** Runs the search and the copy. Run off the main thread. */
  static List<String> run(Context context, Consumer<String> progress) {
    List<String> out = new ArrayList<>();
    out.add("BS6 Probe framework export, " + new Date());
    out.add("Reads system files every app can read, and saves the parts that hold HIMS's"
        + " com.jawon.han classes. Nothing on the device is changed.");
    out.add("");

    try {
      Class<?> c = Class.forName(PROBE_CLASS, false, FrameworkExport.class.getClassLoader());
      out.add(PROBE_CLASS + " is in the system framework (loaded by "
          + (c.getClassLoader() == null ? "the boot class loader" : c.getClassLoader().getClass().getSimpleName())
          + ").");
    } catch (ClassNotFoundException | LinkageError e) {
      out.add(PROBE_CLASS + " isn't in the system framework this app sees.");
    }

    Set<File> candidates = candidates(out);
    out.add(candidates.size() + " framework files to search.");
    List<Match> matches = new ArrayList<>();
    int done = 0;
    for (File f : candidates) {
      done++;
      progress.accept("Searching " + done + " of " + candidates.size() + ": " + f.getName());
      try {
        if (isZip(f)) {
          matches.addAll(searchZip(f));
        } else if (contains(new FileInputStream(f))) {
          matches.add(new Match(f, null));
        }
      } catch (IOException | RuntimeException e) {
        out.add("Couldn't read " + f + ": " + e.getMessage());
      }
    }

    out.add("");
    out.add("== Found ==");
    if (matches.isEmpty()) {
      out.add("No readable framework file mentions com/jawon/han.");
      return out;
    }
    long total = 0;
    for (Match m : matches) {
      long size = size(m);
      total += size;
      out.add(m.file + (m.entry == null ? "" : " (" + m.entry + ")") + ", " + mb(size));
    }

    out.add("");
    out.add("== Saved ==");
    progress.accept("Saving " + matches.size() + " files, " + mb(total) + " before compression…");
    String name = "bs6-han-framework-"
        + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".zip";
    try {
      long saved = save(context, name, matches, out);
      out.add("Saved to Downloads as " + name + ", " + mb(saved) + ". Send this file for analysis.");
    } catch (IOException | RuntimeException e) {
      out.add("Couldn't save it: " + e.getMessage());
    }
    return out;
  }

  private static Set<File> candidates(List<String> out) {
    Set<File> files = new LinkedHashSet<>();
    for (String var : ENV_PATHS) {
      String value = System.getenv(var);
      if (value == null || value.isEmpty()) continue;
      for (String path : value.split(":")) {
        if (!path.isEmpty()) files.add(new File(path));
      }
    }
    for (String dir : DIRS) {
      String[] names = new File(dir).list();
      if (names == null) continue;
      Arrays.sort(names);
      for (String n : names) {
        if (n.endsWith(".jar") || n.endsWith(".apk") || n.endsWith(".vdex") || n.endsWith(".odex")) {
          files.add(new File(dir, n));
        }
      }
    }
    Set<File> readable = new LinkedHashSet<>();
    int unreadable = 0;
    for (File f : files) {
      if (f.isFile() && f.canRead()) readable.add(f);
      else unreadable++;
    }
    if (unreadable > 0) out.add(unreadable + " listed files don't exist or can't be read by apps.");
    return readable;
  }

  private static boolean isZip(File f) {
    String n = f.getName();
    return n.endsWith(".jar") || n.endsWith(".apk");
  }

  private static List<Match> searchZip(File f) throws IOException {
    List<Match> found = new ArrayList<>();
    try (ZipFile zip = new ZipFile(f)) {
      Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry e = entries.nextElement();
        if (!DEX_ENTRY.matcher(e.getName()).matches()) continue;
        if (contains(zip.getInputStream(e))) found.add(new Match(f, e.getName()));
      }
    }
    return found;
  }

  /** Whether the stream contains NEEDLE; closes it. */
  private static boolean contains(InputStream in) throws IOException {
    try (InputStream s = in) {
      byte[] buf = new byte[1 << 16];
      int keep = NEEDLE.length - 1;
      int filled = 0;
      int n;
      while ((n = s.read(buf, filled, buf.length - filled)) > 0) {
        int end = filled + n;
        if (indexOf(buf, end) >= 0) return true;
        // Keep the last few bytes, so a match across two reads isn't missed.
        int from = Math.max(0, end - keep);
        System.arraycopy(buf, from, buf, 0, end - from);
        filled = end - from;
      }
      return false;
    }
  }

  private static int indexOf(byte[] buf, int end) {
    outer:
    for (int i = 0; i + NEEDLE.length <= end; i++) {
      for (int j = 0; j < NEEDLE.length; j++) {
        if (buf[i + j] != NEEDLE[j]) continue outer;
      }
      return i;
    }
    return -1;
  }

  private static long size(Match m) {
    if (m.entry == null) return m.file.length();
    try (ZipFile zip = new ZipFile(m.file)) {
      ZipEntry e = zip.getEntry(m.entry);
      return e == null ? 0 : e.getSize();
    } catch (IOException e) {
      return 0;
    }
  }

  private static String mb(long bytes) {
    return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
  }

  /** Writes the matches into one zip in Downloads; returns its size. */
  private static long save(Context context, String name, List<Match> matches, List<String> out)
      throws IOException {
    ContentResolver resolver = context.getContentResolver();
    ContentValues values = new ContentValues();
    values.put(MediaStore.Downloads.DISPLAY_NAME, name);
    values.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
    values.put(MediaStore.Downloads.IS_PENDING, 1);
    Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
    if (uri == null) throw new IOException("Downloads refused the file");
    boolean ok = false;
    try {
      OutputStream os = resolver.openOutputStream(uri);
      if (os == null) throw new IOException("couldn't write the file");
      try (ZipOutputStream zip = new ZipOutputStream(os)) {
        byte[] buf = new byte[1 << 16];
        for (Match m : matches) {
          if (size(m) > MAX_COPY_BYTES) {
            out.add("Left out " + m.name() + ": larger than " + mb(MAX_COPY_BYTES));
            continue;
          }
          zip.putNextEntry(new ZipEntry(m.name()));
          if (m.entry == null) {
            copy(new FileInputStream(m.file), zip, buf);
          } else {
            try (ZipFile jar = new ZipFile(m.file)) {
              ZipEntry e = jar.getEntry(m.entry);
              if (e != null) copy(jar.getInputStream(e), zip, buf);
            }
          }
          zip.closeEntry();
          out.add("Added " + m.name());
        }
      }
      values.clear();
      values.put(MediaStore.Downloads.IS_PENDING, 0);
      resolver.update(uri, values, null, null);
      ok = true;
    } finally {
      if (!ok) resolver.delete(uri, null, null);
    }
    try (android.database.Cursor c =
        resolver.query(uri, new String[] {MediaStore.Downloads.SIZE}, null, null, null)) {
      return c != null && c.moveToFirst() ? c.getLong(0) : 0;
    }
  }

  private static void copy(InputStream in, OutputStream out, byte[] buf) throws IOException {
    try (InputStream s = in) {
      int n;
      while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
    }
  }
}
