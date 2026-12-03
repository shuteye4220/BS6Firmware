package io.github.shuteye4220.bs6probe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.AssetManager;
import android.content.res.XmlResourceParser;
import android.os.Build;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.accessibility.AccessibilityManager;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.xmlpull.v1.XmlPullParser;

/**
 * Collects what the BrailleSense exposes to an ordinary app. It only looks: it never starts a
 * service, opens a device node or calls a method on a HIMS interface. Binding to a service that is
 * already running and asking for its interface name is the furthest it goes. (Calls are left to
 * {@link HanServices}, behind their own buttons.)
 */
final class Probe {
  interface Progress {
    void onStep(String step);
  }

  private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
  private static final String BACKTALK = "fyi.quin.backtalk";
  private static final String BACKTALK_DISPLAY_PERMISSION =
      "fyi.quin.backtalk.permission.BRAILLE_DISPLAY";

  // Package names or app labels that look like the HIMS / SELVAS braille stack.
  private static final Pattern VENDOR =
      Pattern.compile(
          "(jawon|selvas|hims|dotpad|dotinc|braillesense|\\.han\\.|\\.han$|polaris)",
          Pattern.CASE_INSENSITIVE);
  // System service names worth showing.
  private static final Pattern SERVICE_KEYWORDS =
      Pattern.compile(
          "(\\bhan|hims|jawon|selvas|brl|braille|dotpad|atlas|polaris|scanchip|perkins)",
          Pattern.CASE_INSENSITIVE);
  // Device node names worth showing.
  private static final Pattern DEV_KEYWORDS =
      Pattern.compile(
          "(brl|braille|key|scan|atlas|han|hims|dot|ttyS|ttyMT|ttyGS|ttyACM|spidev|i2c|hidraw|uinput)",
          Pattern.CASE_INSENSITIVE);
  // Interfaces found in the HIMS apps (see docs/service-interfaces.md).
  private static final String[] KNOWN_INTERFACES = {
    "com.jawon.han.input.IHanBrailleInputService",
    "com.jawon.han.output.IHanCellOutService",
    "com.jawon.han.output.IHanLcdOutService",
    "com.selvashc.dotpad.IDotPadLineInterface",
    "com.selvashc.dotpad.IDotPadMathGraphInterface",
    "com.selvashc.dotpad.IDotPadMathFormulaInterface",
    "com.selvashc.han.hanpolarisservice.HanPolarisService",
  };
  private static final String[] KNOWN_NODES = {"/dev/brlkey_lock", "/dev/brlkey_audiomode"};
  private static final long BIND_WAIT_MS = 4000;
  private static final long COMMAND_WAIT_MS = 3000;
  private static final int MANIFEST_COOKIES_TO_TRY = 8;
  private static final int MAX_LISTED_NODES = 200;

  private final Context context;
  private final PackageManager pm;
  private final List<String> body = new ArrayList<>();

  // For the summary.
  private final List<PackageInfo> vendorPackages = new ArrayList<>();
  private final Map<String, List<String>> actionsByComponent = new LinkedHashMap<>();
  private final Map<String, String> bindResults = new LinkedHashMap<>();
  private final Map<String, String> connectedInterfaces = new LinkedHashMap<>();
  // System services (ServiceManager) this app got a handle to: name -> interface.
  private final Map<String, String> systemInterfaces = new LinkedHashMap<>();
  private int platformSigned;
  private int servicesTotal;
  private int servicesExported;
  private int servicesOpen;

  Probe(Context context) {
    this.context = context.getApplicationContext();
    this.pm = this.context.getPackageManager();
  }

  /** Runs every check and returns the report, one line per item. Call off the main thread. */
  List<String> run(Progress progress) {
    section("Device", progress, this::device);
    section("HIMS packages", progress, this::packages);
    section("Service connections", progress, this::bindServices);
    section("System services", progress, this::systemServices);
    section("Device nodes", progress, this::deviceNodes);
    section("Input devices", progress, this::inputDevices);
    section("Screen readers and keyboard", progress, this::accessibility);
    section("Backtalk", progress, this::backtalk);

    List<String> report = new ArrayList<>();
    report.add("BS6 Probe report, " + new java.util.Date());
    report.add("");
    report.addAll(summary());
    report.add("");
    report.addAll(body);
    return report;
  }

  private interface Step {
    void run() throws Exception;
  }

  private void section(String title, Progress progress, Step step) {
    progress.onStep(title);
    body.add("== " + title + " ==");
    try {
      step.run();
    } catch (Throwable t) {
      body.add("This check failed: " + t);
    }
    body.add("");
  }

  private void add(String line) {
    body.add(line);
  }

  // ---- Device ----

  private void device() {
    add("Model: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")");
    add("Android " + Build.VERSION.RELEASE + ", API " + Build.VERSION.SDK_INT);
    add("Build: " + Build.DISPLAY);
    add("Fingerprint: " + Build.FINGERPRINT);
  }

  // ---- Packages, components, permissions ----

  private void packages() {
    int flags =
        PackageManager.GET_SERVICES
            | PackageManager.GET_RECEIVERS
            | PackageManager.GET_PROVIDERS
            | PackageManager.GET_PERMISSIONS
            | PackageManager.GET_SIGNING_CERTIFICATES
            | PackageManager.MATCH_DISABLED_COMPONENTS;
    String ownPackage = context.getPackageName();
    for (ApplicationInfo app : pm.getInstalledApplications(0)) {
      if (app.packageName.equals(ownPackage)) {
        continue;
      }
      // Loading a label is slow, so only do it when the package name doesn't already match.
      if (!VENDOR.matcher(app.packageName).find()
          && !VENDOR.matcher(String.valueOf(pm.getApplicationLabel(app))).find()) {
        continue;
      }
      try {
        // One package at a time, so a big result never overflows the Binder buffer.
        vendorPackages.add(pm.getPackageInfo(app.packageName, flags));
      } catch (PackageManager.NameNotFoundException e) {
        add(app.packageName + ": disappeared while probing");
      } catch (RuntimeException e) {
        add(app.packageName + ": couldn't read its details: " + e);
      }
    }
    if (vendorPackages.isEmpty()) {
      add("No HIMS or SELVAS packages found.");
      return;
    }
    for (PackageInfo info : vendorPackages) {
      describePackage(info);
    }
  }

  private void describePackage(PackageInfo info) {
    ApplicationInfo app = info.applicationInfo;
    add("Package " + info.packageName + " (" + pm.getApplicationLabel(app) + ")");
    add("  version " + info.versionName + ", uid " + app.uid);
    add("  path " + app.sourceDir);
    List<String> traits = new ArrayList<>();
    if ((app.flags & ApplicationInfo.FLAG_SYSTEM) != 0) traits.add("system app");
    if ((app.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) traits.add("updated");
    if (app.sourceDir != null && app.sourceDir.contains("/priv-app/")) traits.add("privileged");
    if (!app.enabled) traits.add("disabled");
    boolean platform = isPlatformSigned(info.packageName);
    if (platform) {
      platformSigned++;
      traits.add("signed with the platform key");
    }
    add("  " + (traits.isEmpty() ? "ordinary app" : String.join(", ", traits)));
    @SuppressWarnings("deprecation")
    String sharedUser = info.sharedUserId;
    if (sharedUser != null) add("  shared user " + sharedUser);
    add("  signing certificate " + certificateDigest(info));

    if (info.permissions != null) {
      for (PermissionInfo permission : info.permissions) {
        add("  declares permission " + permission.name + " (" + protection(permission) + ")");
      }
    }

    readManifestActions(info.packageName);

    if (info.services != null) {
      for (ServiceInfo service : info.services) {
        servicesTotal++;
        if (service.exported) servicesExported++;
        String access = access(service.exported, service.permission);
        if (service.exported && isOpen(service.permission)) servicesOpen++;
        add("  service " + service.name + ": " + access + process(service.processName, info));
        addActions(service.name);
      }
    }
    if (info.receivers != null) {
      for (ActivityInfo receiver : info.receivers) {
        if (!receiver.exported) continue;
        add("  receiver " + receiver.name + ": " + access(true, receiver.permission));
        addActions(receiver.name);
      }
    }
    if (info.providers != null) {
      for (ProviderInfo provider : info.providers) {
        if (!provider.exported) continue;
        add(
            "  provider "
                + provider.authority
                + ": read "
                + access(true, provider.readPermission)
                + "; write "
                + access(true, provider.writePermission));
      }
    }
  }

  private String process(String processName, PackageInfo info) {
    return processName == null || processName.equals(info.packageName)
        ? ""
        : ", process " + processName;
  }

  private void addActions(String component) {
    List<String> actions = actionsByComponent.get(component);
    if (actions != null && !actions.isEmpty()) {
      add("    actions: " + String.join(", ", actions));
    }
  }

  private boolean isPlatformSigned(String packageName) {
    try {
      return pm.checkSignatures("android", packageName) == PackageManager.SIGNATURE_MATCH;
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static String certificateDigest(PackageInfo info) {
    SigningInfo signing = info.signingInfo;
    if (signing == null) return "unknown";
    Signature[] signatures =
        signing.hasMultipleSigners()
            ? signing.getApkContentsSigners()
            : signing.getSigningCertificateHistory();
    if (signatures == null || signatures.length == 0) return "unknown";
    // The history runs from the oldest certificate to the current one.
    Signature current = signatures[signatures.length - 1];
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(current.toByteArray());
      StringBuilder hex = new StringBuilder();
      for (int i = 0; i < 8; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
      return "SHA-256 " + hex + "…";
    } catch (Exception e) {
      return "unknown (" + e + ")";
    }
  }

  /** Who can use a component that is guarded by the given permission. */
  private String access(boolean exported, String permission) {
    if (!exported) return "not exported, so apps can't use it";
    if (permission == null) return "open to any app";
    PermissionInfo info = permissionInfo(permission);
    if (info == null) return "guarded by " + permission + ", which nothing declares";
    return "guarded by " + permission + " (" + protection(info) + ")";
  }

  /** Whether an ordinary app could use a component that is guarded by this permission. */
  private boolean isOpen(String permission) {
    if (permission == null) return true;
    PermissionInfo info = permissionInfo(permission);
    return info != null && info.getProtection() == PermissionInfo.PROTECTION_NORMAL;
  }

  private PermissionInfo permissionInfo(String permission) {
    try {
      return pm.getPermissionInfo(permission, 0);
    } catch (PackageManager.NameNotFoundException e) {
      return null;
    }
  }

  private static String protection(PermissionInfo info) {
    String base;
    switch (info.getProtection()) {
      case PermissionInfo.PROTECTION_NORMAL:
        base = "normal: any app that asks gets it";
        break;
      case PermissionInfo.PROTECTION_DANGEROUS:
        base = "dangerous: the user grants it";
        break;
      case PermissionInfo.PROTECTION_SIGNATURE:
        base = "signature: only apps with the same signing key";
        break;
      case 3: // PROTECTION_SIGNATURE_OR_SYSTEM, deprecated
        base = "signature or system";
        break;
      case 4: // PROTECTION_INTERNAL
        base = "internal";
        break;
      default:
        base = "protection " + info.getProtection();
    }
    int flags = info.getProtectionFlags();
    List<String> extra = new ArrayList<>();
    if ((flags & PermissionInfo.PROTECTION_FLAG_PRIVILEGED) != 0) extra.add("privileged apps");
    if ((flags & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0) extra.add("development");
    if ((flags & PermissionInfo.PROTECTION_FLAG_APPOP) != 0) extra.add("app op");
    if ((flags & PermissionInfo.PROTECTION_FLAG_PREINSTALLED) != 0) extra.add("preinstalled");
    if ((flags & PermissionInfo.PROTECTION_FLAG_INSTALLER) != 0) extra.add("installer");
    if ((flags & PermissionInfo.PROTECTION_FLAG_SETUP) != 0) extra.add("setup wizard");
    return extra.isEmpty() ? base : base + "; also " + String.join(", ", extra);
  }

  /**
   * Reads the intent actions of each component from the package's manifest. PackageManager doesn't
   * give intent filters, and the actions often name the interface a service offers.
   */
  private void readManifestActions(String packageName) {
    AssetManager assets;
    try {
      assets = pm.getResourcesForApplication(packageName).getAssets();
    } catch (Exception e) {
      add("  couldn't open its manifest: " + e);
      return;
    }
    // Without a cookie, Android looks through the asset paths from the last added, which is
    // normally the package's own APK. Otherwise check each asset path in turn.
    String firstError = null;
    try (XmlResourceParser parser = assets.openXmlResourceParser("AndroidManifest.xml")) {
      if (parseManifest(parser, packageName)) return;
      firstError = "default lookup found another package's manifest";
    } catch (Exception e) {
      firstError = e.toString();
    }
    for (int cookie = 1; cookie <= MANIFEST_COOKIES_TO_TRY; cookie++) {
      try (XmlResourceParser parser = assets.openXmlResourceParser(cookie, "AndroidManifest.xml")) {
        if (parseManifest(parser, packageName)) return;
      } catch (Exception e) {
        // No asset path with this cookie, or not this package's manifest: try the next.
      }
    }
    add("  couldn't read the intent actions in its manifest (" + firstError + ")");
  }

  private boolean parseManifest(XmlResourceParser parser, String packageName) throws Exception {
    String component = null;
    String componentTag = null;
    boolean inFilter = false;
    boolean checkedPackage = false;
    Map<String, List<String>> found = new LinkedHashMap<>();
    for (int event = parser.next();
        event != XmlPullParser.END_DOCUMENT;
        event = parser.next()) {
      if (event == XmlPullParser.START_TAG) {
        String tag = parser.getName();
        if (!checkedPackage) {
          checkedPackage = true;
          if (!"manifest".equals(tag) || !packageName.equals(parser.getAttributeValue(null, "package"))) {
            return false;
          }
        } else if (tag.equals("service")
            || tag.equals("receiver")
            || tag.equals("provider")
            || tag.equals("activity")
            || tag.equals("activity-alias")) {
          component = fullName(packageName, parser.getAttributeValue(ANDROID_NS, "name"));
          componentTag = tag;
        } else if (tag.equals("intent-filter")) {
          inFilter = true;
        } else if (tag.equals("action") && inFilter && component != null) {
          String action = parser.getAttributeValue(ANDROID_NS, "name");
          if (action != null) found.computeIfAbsent(component, k -> new ArrayList<>()).add(action);
        }
      } else if (event == XmlPullParser.END_TAG) {
        String tag = parser.getName();
        if (tag.equals("intent-filter")) {
          inFilter = false;
        } else if (tag.equals(componentTag)) {
          component = null;
          componentTag = null;
        }
      }
    }
    if (!checkedPackage) return false;
    actionsByComponent.putAll(found);
    return true;
  }

  private static String fullName(String packageName, String name) {
    if (name == null) return null;
    if (name.startsWith(".")) return packageName + name;
    if (!name.contains(".")) return packageName + "." + name;
    return name;
  }

  // ---- Service connections ----

  /** A connection to one service, which records what happened. */
  private static final class Connection implements ServiceConnection {
    volatile String result;

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
      String descriptor;
      try {
        descriptor = binder.getInterfaceDescriptor();
      } catch (RemoteException e) {
        descriptor = null;
      }
      result =
          descriptor == null || descriptor.isEmpty()
              ? "connected; it didn't name its interface"
              : "connected; interface " + descriptor;
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {}

    @Override
    public void onNullBinding(ComponentName name) {
      result = "connected, but it offers no interface";
    }

    @Override
    public void onBindingDied(ComponentName name) {
      result = "the connection died";
    }
  }

  private void bindServices() throws InterruptedException {
    add("The probe connects only to services that are already running. It doesn't start any.");
    Map<String, Connection> pending = new LinkedHashMap<>();
    ExecutorService callbacks = Executors.newSingleThreadExecutor();
    try {
      for (PackageInfo info : vendorPackages) {
        if (info.services == null) continue;
        for (ServiceInfo service : info.services) {
          if (!service.exported) continue;
          String key = info.packageName + "/" + service.name;
          Intent intent = new Intent().setComponent(new ComponentName(info.packageName, service.name));
          Connection connection = new Connection();
          try {
            // No BIND_AUTO_CREATE: a service that isn't running stays stopped.
            if (context.bindService(intent, 0, callbacks, connection)) {
              pending.put(key, connection);
            } else {
              bindResults.put(key, "Android refused the connection");
            }
          } catch (SecurityException e) {
            bindResults.put(key, "blocked: " + e.getMessage());
          } catch (RuntimeException e) {
            bindResults.put(key, "failed: " + e);
          }
        }
      }

      long deadline = SystemClock.uptimeMillis() + BIND_WAIT_MS;
      while (SystemClock.uptimeMillis() < deadline && !allAnswered(pending)) {
        Thread.sleep(100);
      }

      for (Map.Entry<String, Connection> entry : pending.entrySet()) {
        String result = entry.getValue().result;
        if (result == null) {
          result = "allowed, but it isn't running, so there was no answer";
        } else if (result.startsWith("connected; interface ")) {
          connectedInterfaces.put(entry.getKey(), result.substring("connected; interface ".length()));
        }
        bindResults.put(entry.getKey(), result);
        try {
          context.unbindService(entry.getValue());
        } catch (RuntimeException e) {
          // Already gone.
        }
      }
    } finally {
      callbacks.shutdown();
    }

    if (bindResults.isEmpty()) {
      add("No exported HIMS services to try.");
    }
    for (Map.Entry<String, String> entry : bindResults.entrySet()) {
      add(entry.getKey() + ": " + entry.getValue());
    }
  }

  private static boolean allAnswered(Map<String, Connection> pending) {
    for (Connection connection : pending.values()) {
      if (connection.result == null) return false;
    }
    return true;
  }

  // ---- System services (ServiceManager) ----

  private void systemServices() throws Exception {
    String[] names = null;
    try {
      Class<?> serviceManager = Class.forName("android.os.ServiceManager");
      names = (String[]) serviceManager.getMethod("listServices").invoke(null);
      add("ServiceManager lists " + names.length + " services.");
      int shown = 0;
      for (String name : names) {
        if (!SERVICE_KEYWORDS.matcher(name).find()) continue;
        shown++;
        String descriptor;
        try {
          IBinder binder =
              (IBinder) serviceManager.getMethod("checkService", String.class).invoke(null, name);
          descriptor = binder == null ? "not available to this app" : binder.getInterfaceDescriptor();
          if (binder != null && descriptor != null) systemInterfaces.put(name, descriptor);
        } catch (Exception e) {
          descriptor = "couldn't ask: " + rootCause(e);
        }
        add("  " + name + ": " + descriptor);
      }
      if (shown == 0) add("None of them look like HIMS services.");
    } catch (Exception e) {
      add("Android doesn't let this app list system services: " + rootCause(e));
    }

    // The shell's own listing, which SELinux may refuse.
    List<String> lines = runCommand("/system/bin/service", "list");
    if (lines == null) {
      add("The service command didn't answer.");
      return;
    }
    int matching = 0;
    for (String line : lines) {
      if (SERVICE_KEYWORDS.matcher(line).find()) {
        if (matching == 0) add("From the service command:");
        add("  " + line.trim());
        matching++;
      }
    }
    if (matching == 0) {
      add(
          "The service command gave "
              + lines.size()
              + " lines, none about HIMS"
              + (lines.isEmpty() ? "." : ". First line: " + lines.get(0)));
    }
  }

  private static String rootCause(Throwable t) {
    while (t.getCause() != null) t = t.getCause();
    return t.toString();
  }

  /** Runs a command and returns its output, or null if it didn't finish in time. */
  private static List<String> runCommand(String... command) throws Exception {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    ExecutorService reader = Executors.newSingleThreadExecutor();
    try {
      Future<List<String>> output =
          reader.submit(
              () -> {
                List<String> lines = new ArrayList<>();
                try (BufferedReader in =
                    new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                  for (String line = in.readLine(); line != null; line = in.readLine()) {
                    lines.add(line);
                  }
                }
                return lines;
              });
      return output.get(COMMAND_WAIT_MS, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.TimeoutException e) {
      return null;
    } finally {
      process.destroy();
      reader.shutdownNow();
    }
  }

  // ---- Device nodes ----

  private void deviceNodes() {
    add("The probe only checks whether nodes exist. It never opens them.");
    for (String path : KNOWN_NODES) {
      File node = new File(path);
      if (!node.exists()) {
        add(path + ": not visible (missing, or hidden from apps by SELinux)");
      } else {
        add(path + ": exists; read " + yesNo(node.canRead()) + ", write " + yesNo(node.canWrite()));
      }
    }
    listMatching("/dev");
    listMatching("/sys/class/misc");
  }

  private void listMatching(String directory) {
    String[] names = new File(directory).list();
    if (names == null) {
      add(directory + ": apps can't list it");
      return;
    }
    Arrays.sort(names);
    List<String> matching = new ArrayList<>();
    for (String name : names) {
      if (DEV_KEYWORDS.matcher(name).find()) matching.add(name);
      if (matching.size() >= MAX_LISTED_NODES) break;
    }
    add(
        directory
            + ": "
            + names.length
            + " entries"
            + (matching.isEmpty() ? ", none of interest" : "; of interest: " + String.join(", ", matching)));
  }

  private static String yesNo(boolean value) {
    return value ? "yes" : "no";
  }

  // ---- Input devices ----

  private void inputDevices() {
    for (int id : InputDevice.getDeviceIds()) {
      InputDevice device = InputDevice.getDevice(id);
      if (device == null) continue;
      add(
          String.format(
              Locale.ROOT,
              "%s: vendor %04x, product %04x, %s%s, sources %s",
              device.getName(),
              device.getVendorId(),
              device.getProductId(),
              keyboardType(device.getKeyboardType()),
              device.isVirtual() ? ", virtual" : "",
              sources(device.getSources())));
    }
    // The kernel's view, which may name the braille keyboard's driver.
    File procDevices = new File("/proc/bus/input/devices");
    try (BufferedReader in = new BufferedReader(new FileReader(procDevices))) {
      add("From /proc/bus/input/devices:");
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        if (line.startsWith("N: ") || line.startsWith("H: ")) add("  " + line.substring(3));
      }
    } catch (Exception e) {
      add("/proc/bus/input/devices: apps can't read it");
    }
  }

  static String keyboardType(int type) {
    switch (type) {
      case InputDevice.KEYBOARD_TYPE_ALPHABETIC:
        return "full keyboard";
      case InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC:
        return "keys";
      default:
        return "no keys";
    }
  }

  static String sources(int sources) {
    List<String> names = new ArrayList<>();
    if ((sources & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD) names.add("keyboard");
    if ((sources & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD) names.add("d-pad");
    if ((sources & InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN) names.add("touchscreen");
    if ((sources & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) names.add("mouse");
    if ((sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) names.add("joystick");
    return names.isEmpty()
        ? String.format(Locale.ROOT, "0x%08x", sources)
        : String.join(", ", names) + String.format(Locale.ROOT, " (0x%08x)", sources);
  }

  // ---- Accessibility and input method ----

  private void accessibility() {
    String enabled =
        Settings.Secure.getString(
            context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
    Set<String> enabledIds = new LinkedHashSet<>();
    if (enabled != null && !enabled.isEmpty()) {
      for (String id : enabled.split(":")) {
        ComponentName component = ComponentName.unflattenFromString(id);
        enabledIds.add(component == null ? id : component.flattenToShortString());
      }
    }
    AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
    if (manager != null) {
      for (AccessibilityServiceInfo info : manager.getInstalledAccessibilityServiceList()) {
        String id = info.getId();
        add(
            "Accessibility service "
                + id
                + (enabledIds.contains(id) ? ": on" : ": off")
                + ", "
                + (info.getResolveInfo() == null ? "" : info.getResolveInfo().loadLabel(pm))
                + ((info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0
                    ? ", can intercept key presses"
                    : ""));
      }
    }
    add("Enabled list as stored: " + (enabled == null ? "none" : enabled));
    add(
        "Current keyboard: "
            + Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD));
  }

  // ---- Backtalk ----

  private void backtalk() {
    try {
      PackageInfo info = pm.getPackageInfo(BACKTALK, 0);
      add("Backtalk " + info.versionName + " is installed.");
    } catch (PackageManager.NameNotFoundException e) {
      add("Backtalk isn't installed.");
    }
    PermissionInfo permission = permissionInfo(BACKTALK_DISPLAY_PERMISSION);
    add(
        "Its braille display permission: "
            + (permission == null ? "not declared on this device" : protection(permission)));
  }

  // ---- Summary ----

  private List<String> summary() {
    List<String> lines = new ArrayList<>();
    lines.add("== Summary ==");
    lines.add(
        "HIMS packages: "
            + vendorPackages.size()
            + ", of which "
            + platformSigned
            + " are signed with the platform key.");
    lines.add(
        "Their services: "
            + servicesTotal
            + ", exported "
            + servicesExported
            + ", open to an ordinary app "
            + servicesOpen
            + ".");

    for (String known : KNOWN_INTERFACES) {
      List<String> hosts = new ArrayList<>();
      for (Map.Entry<String, List<String>> entry : actionsByComponent.entrySet()) {
        for (String action : entry.getValue()) {
          if (action.contains(known) || known.endsWith("." + action)) hosts.add(entry.getKey());
        }
      }
      for (Map.Entry<String, String> entry : connectedInterfaces.entrySet()) {
        if (entry.getValue().equals(known)) hosts.add(entry.getKey() + " (connected)");
      }
      for (Map.Entry<String, String> entry : systemInterfaces.entrySet()) {
        if (entry.getValue().equals(known)) hosts.add("system service " + entry.getKey() + " (handle obtained)");
      }
      lines.add(
          shortName(known)
              + ": "
              + (hosts.isEmpty() ? "not found by name" : String.join(", ", new LinkedHashSet<>(hosts))));
    }

    if (!systemInterfaces.isEmpty()) {
      lines.add(
          "System services this app got a handle to (Android allowed the lookup; whether each one"
              + " accepts calls is what the Braille service test checks):");
      for (Map.Entry<String, String> entry : systemInterfaces.entrySet()) {
        lines.add("  " + entry.getKey() + ": " + entry.getValue());
      }
    }
    if (connectedInterfaces.isEmpty()) {
      lines.add(
          "Verdict: no HIMS service answered an ordinary app. Look at the connection results below:"
              + " \"blocked\" means a bridge would need root or HIMS's signing key, and \"isn't"
              + " running\" means the probe couldn't tell.");
    } else {
      lines.add("Verdict: an ordinary app reached these HIMS interfaces:");
      for (Map.Entry<String, String> entry : connectedInterfaces.entrySet()) {
        lines.add("  " + entry.getValue() + " from " + entry.getKey());
      }
    }
    return lines;
  }

  private static String shortName(String name) {
    return name.substring(name.lastIndexOf('.') + 1);
  }
}
