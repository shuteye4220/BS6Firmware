package io.github.shuteye4220.bs6probe;

import android.app.Activity;
import android.app.AlertDialog;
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
  private Button services;
  private Button export;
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

    int[] keyTests = {R.id.keytest1, R.id.keytest2, R.id.keytest3, R.id.keytest4};
    for (int i = 0; i < keyTests.length; i++) {
      int mode = i;
      Button b = findViewById(keyTests[i]);
      b.setText("Key test " + (i + 1) + ": " + KeyTestActivity.MODE_NAMES[i]
          + (mode == KeyTestActivity.MODE_LISTENER ? " (asks first)" : ""));
      b.setOnClickListener(
          v -> {
            if (mode == KeyTestActivity.MODE_LISTENER) confirmListener();
            else startActivity(KeyTestActivity.intent(this, mode));
          });
    }
    bindPreference(R.id.guide, KeyTestActivity.PREF_GUIDE);
    bindPreference(R.id.speak, KeyTestActivity.PREF_SPEAK);
    services = findViewById(R.id.servicetest);
    services.setOnClickListener(v -> runServiceTest());
    export = findViewById(R.id.exportframework);
    export.setOnClickListener(v -> runExport());
  }

  /** Finds and saves the framework files holding HIMS's interfaces; can take a minute. */
  private void runExport() {
    if (probing) return;
    probing = true;
    setBusy(true);
    setStatus("Searching the framework files. This can take a minute.");
    new Thread(
            () -> {
              List<String> result =
                  FrameworkExport.run(
                      getApplicationContext(), step -> runOnUiThread(() -> setStatus(step)));
              runOnUiThread(
                  () -> {
                    probing = false;
                    reportPrefix = "bs6-framework-scan";
                    showReport(result, "Framework search done. What it found and saved is at the end of the list.");
                  });
            },
            "framework-export")
        .start();
  }

  private void setBusy(boolean busy) {
    run.setEnabled(!busy);
    services.setEnabled(!busy);
    export.setEnabled(!busy);
  }

  private void bindPreference(int id, String key) {
    CheckBox box = findViewById(id);
    android.content.SharedPreferences prefs =
        getSharedPreferences(KeyTestActivity.PREFS, MODE_PRIVATE);
    box.setChecked(prefs.getBoolean(key, true));
    box.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(key, on).apply());
  }

  /** The listener changes what the input service does, so say what may happen first. */
  private void confirmListener() {
    new AlertDialog.Builder(this)
        .setTitle("Raw braille key listener")
        .setMessage(
            "This asks the BrailleSense's braille input service to send its Perkins key events to"
                + " this app as well, while a key test runs. That's the first time the probe asks a"
                + " HIMS service to change anything.\n\n"
                + "It switches itself off when the test ends, and after two and a half minutes at the"
                + " latest. If the BrailleSense keys behave oddly afterwards, restart it by holding"
                + " the power button.")
        .setPositiveButton("Start", (d, w) -> startActivity(
            KeyTestActivity.intent(this, KeyTestActivity.MODE_LISTENER)))
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void runServiceTest() {
    if (probing) return;
    probing = true;
    setBusy(true);
    setStatus("Testing the braille services…");
    new Thread(
            () -> {
              List<String> result = HanServices.report(getApplicationContext());
              runOnUiThread(
                  () -> {
                    probing = false;
                    reportPrefix = "bs6-services";
                    showReport(result, "Braille service test done. The summary is at the top.");
                  });
            },
            "service-test")
        .start();
  }

  @Override
  protected void onResume() {
    super.onResume();
    List<String> keyLog = Results.take();
    if (keyLog != null) {
      reportPrefix = Results.name();
      showReport(keyLog, "Key test finished. Its log is in the list below.");
    }
  }

  private void runProbe() {
    if (probing) return;
    probing = true;
    setBusy(true);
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
    setBusy(probing);
    save.setEnabled(true);
    share.setEnabled(true);
    // Save straight away, so no report is lost when the next one replaces it on screen.
    Uri uri = saveReport();
    if (uri != null) setStatus(message + " Saved to Downloads as " + savedName + ".");
    // Otherwise saveReport has already said why it couldn't save.
    // The screen just changed under the screen reader, which can leave it acting on an outdated
    // picture of it (a press on a button then did nothing until the user left and came back).
    // Moving its focus to the status line makes it take a fresh look, and reads the status.
    status.postDelayed(
        () -> {
          if (!isDestroyed()) {
            status.performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
          }
        },
        500);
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
