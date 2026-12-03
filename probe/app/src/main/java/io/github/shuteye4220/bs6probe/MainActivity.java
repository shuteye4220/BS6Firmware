package io.github.shuteye4220.bs6probe;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.TextView;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Runs the probe or a key test and lets the user read, save and share the report. */
public class MainActivity extends Activity {
  private TextView status;
  private Button run;
  private Button save;
  private Button share;
  private ArrayAdapter<String> adapter;
  private final List<String> report = new ArrayList<>();
  // The saved copy of the current report, so sharing doesn't save it twice.
  private Uri savedUri;
  private String savedName;
  // Start of the saved file's name: which kind of report is showing.
  private String reportPrefix = "bs6-probe";
  private boolean probing;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_main);
    status = findViewById(R.id.status);
    run = findViewById(R.id.run);
    save = findViewById(R.id.save);
    share = findViewById(R.id.share);
    ListView lines = findViewById(R.id.lines);
    adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
    lines.setAdapter(adapter);

    run.setOnClickListener(v -> runProbe());
    save.setOnClickListener(
        v -> {
          Uri uri = saveReport();
          if (uri != null) setStatus("Saved to Downloads as " + savedName + ".");
        });
    share.setOnClickListener(v -> shareReport());

    int[] keyTests = {R.id.keytest1, R.id.keytest2, R.id.keytest3};
    for (int i = 0; i < keyTests.length; i++) {
      int mode = i;
      Button b = findViewById(keyTests[i]);
      b.setText("Key test " + (i + 1) + ": " + KeyTestActivity.MODE_NAMES[i]);
      b.setOnClickListener(v -> startActivity(KeyTestActivity.intent(this, mode)));
    }
    CheckBox speak = findViewById(R.id.speak);
    speak.setChecked(
        getSharedPreferences(KeyTestActivity.PREFS, MODE_PRIVATE)
            .getBoolean(KeyTestActivity.PREF_SPEAK, true));
    speak.setOnCheckedChangeListener(
        (box, on) ->
            getSharedPreferences(KeyTestActivity.PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KeyTestActivity.PREF_SPEAK, on)
                .apply());
  }

  @Override
  protected void onResume() {
    super.onResume();
    List<String> keyLog = KeyTestActivity.takeLog();
    if (keyLog != null) {
      reportPrefix = "bs6-" + KeyTestActivity.takenMode();
      showReport(keyLog, "Key test finished. Its log is in the list below. Save or share it to send it.");
    }
  }

  private void runProbe() {
    probing = true;
    run.setEnabled(false);
    save.setEnabled(false);
    share.setEnabled(false);
    setStatus("Probing…");
    new Thread(
            () -> {
              List<String> result = new Probe(this).run(step -> runOnUiThread(() -> setStatus("Probing: " + step)));
              runOnUiThread(() -> probeDone(result, "Done. The summary is at the top of the list below. Save or share the report to send it."));
            },
            "probe")
        .start();
  }

  private void probeDone(List<String> result, String message) {
    probing = false;
    reportPrefix = "bs6-probe";
    showReport(result, message);
  }

  private void showReport(List<String> result, String message) {
    if (isDestroyed()) return;
    report.clear();
    report.addAll(result);
    savedUri = null;
    adapter.clear();
    adapter.addAll(result);
    run.setEnabled(!probing);
    save.setEnabled(true);
    share.setEnabled(true);
    setStatus(message);
  }

  private void setStatus(String text) {
    status.setText(text);
  }

  private Uri saveReport() {
    if (savedUri != null) return savedUri;
    String name =
        reportPrefix + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".txt";
    ContentResolver resolver = getContentResolver();
    ContentValues values = new ContentValues();
    values.put(MediaStore.Downloads.DISPLAY_NAME, name);
    values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
    values.put(MediaStore.Downloads.IS_PENDING, 1);
    Uri uri = null;
    try {
      uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
      if (uri == null) throw new IllegalStateException("Downloads refused the file");
      try (OutputStream out = resolver.openOutputStream(uri)) {
        if (out == null) throw new IllegalStateException("couldn't write the file");
        out.write(String.join("\n", report).concat("\n").getBytes(StandardCharsets.UTF_8));
      }
      values.clear();
      values.put(MediaStore.Downloads.IS_PENDING, 0);
      resolver.update(uri, values, null, null);
      savedUri = uri;
      savedName = name;
      return uri;
    } catch (Exception e) {
      if (uri != null) resolver.delete(uri, null, null);
      setStatus("Couldn't save the report: " + e.getMessage());
      return null;
    }
  }

  private void shareReport() {
    Uri uri = saveReport();
    if (uri == null) return;
    Intent send =
        new Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "BS6 Probe report " + savedName)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    startActivity(Intent.createChooser(send, "Share report"));
  }
}
