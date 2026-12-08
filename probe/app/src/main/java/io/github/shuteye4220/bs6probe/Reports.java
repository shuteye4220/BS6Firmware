package io.github.shuteye4220.bs6probe;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Saves reports to the Downloads folder. */
final class Reports {
  /** A saved report. */
  static final class Saved {
    final Uri uri;
    final String name;

    Saved(Uri uri, String name) {
      this.uri = uri;
      this.name = name;
    }
  }

  private Reports() {}

  /** Saves lines as a text file named prefix plus the date and time. */
  static Saved save(Context context, String prefix, List<String> lines) throws IOException {
    String name =
        prefix + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".txt";
    ContentResolver resolver = context.getContentResolver();
    ContentValues values = new ContentValues();
    values.put(MediaStore.Downloads.DISPLAY_NAME, name);
    values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
    values.put(MediaStore.Downloads.IS_PENDING, 1);
    Uri uri = null;
    try {
      uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
      if (uri == null) throw new IOException("Downloads refused the file");
      try (OutputStream out = resolver.openOutputStream(uri)) {
        if (out == null) throw new IOException("couldn't write the file");
        out.write(String.join("\n", lines).concat("\n").getBytes(StandardCharsets.UTF_8));
      }
      values.clear();
      values.put(MediaStore.Downloads.IS_PENDING, 0);
      resolver.update(uri, values, null, null);
      return new Saved(uri, name);
    } catch (IOException | RuntimeException e) {
      if (uri != null) {
        try {
          resolver.delete(uri, null, null);
        } catch (RuntimeException ignored) {
          // Leave the unfinished file; the first failure is the one to report.
        }
      }
      throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
    }
  }
}
