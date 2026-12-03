package io.github.shuteye4220.bs6probe;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Talks to the HIMS braille system services (han_brailleinput, han_cellout and the rest).
 *
 * <p>Instead of guessing method numbers, it loads each service's interface classes from a HIMS app
 * that ships them and reads the exact numbers from there. Classes are loaded without running their
 * static code until it's needed, and only the AIDL interface classes are ever used.
 *
 * <p>Safety: {@link #report} calls only methods with no arguments whose names say they read
 * something (get…, is…, has…, and two named checks), and never one whose name suggests a change.
 * Nothing is written to the braille cells or the LCD. {@link Listener} is the one exception that
 * changes state: it registers a key callback, which it always removes again.
 */
final class HanServices {
  static final String[] SERVICES = {
    "han_brailleinput", "han_cellout", "han_lcdout", "han_beep", "han_devicecontrol", "han_network",
  };
  static final String INPUT_SERVICE = "han_brailleinput";
  private static final String CALLBACK = "com.jawon.han.input.IHanBrailleInputServiceCallback";
  private static final long CALL_TIMEOUT_MS = 3000;

  // HIMS apps most likely to carry the interface classes; tried first.
  private static final String[] LIKELY_PACKAGES = {
    "com.jawon.han.haninputmethod",
    "com.jawon.han.accessibility",
    "com.selvashc.screenreader",
    "com.jawon.han.systemui",
    "com.jawon.han.launcher",
    "com.selvashc.han.hanpolarisservice",
    "com.jawon.han.settingsprovider",
    "com.jawon.haninformation",
    "com.jawon.hanupdate",
  };
  private static final String[] PACKAGE_PREFIXES = {"com.jawon.", "com.selvashc.", "com.selvas."};

  // Read-only by name. A method is called only if it passes both tests below.
  private static final Set<String> NAMED_CHECKS =
      new LinkedHashSet<>(Arrays.asList("checkUpgradeStatus", "checkTTSStopFlag"));
  // Words that, anywhere in a method's name, mean it may change something.
  private static final Set<String> CHANGING_WORDS =
      new LinkedHashSet<>(
          Arrays.asList(
              "and", "or", "then", "set", "reset", "erase", "clear", "delete", "remove", "update",
              "upgrade", "write", "power", "format", "play", "inject", "lock", "unlock", "release",
              "print", "register", "unregister", "start", "stop", "send", "enable", "disable",
              "toggle", "init", "open", "close", "connect", "flash", "save", "beep", "vibrate",
              "reboot", "shutdown", "install", "apply", "change", "put", "add", "run", "create",
              "show", "hide", "move", "mute", "copy", "push", "kill", "wipe", "factory"));

  private static final Map<String, ClassLoader> loaders = new HashMap<>();

  private HanServices() {}

  static IBinder service(String name) throws ReflectiveOperationException {
    Class<?> sm = Class.forName("android.os.ServiceManager");
    return (IBinder) sm.getMethod("checkService", String.class).invoke(null, name);
  }

  /** A class found in a HIMS app, and which app it came from. */
  static final class Found {
    final Class<?> cls;
    final String fromPackage;

    Found(Class<?> cls, String fromPackage) {
      this.cls = cls;
      this.fromPackage = fromPackage;
    }
  }

  /** Finds className in a HIMS app without initializing it. */
  static Found load(Context context, String className) throws ClassNotFoundException {
    for (String pkg : candidatePackages(context)) {
      ClassLoader loader = loaderFor(context, pkg);
      if (loader == null) continue;
      try {
        return new Found(Class.forName(className, false, loader), pkg);
      } catch (ClassNotFoundException | LinkageError e) {
        // Not in this app: try the next.
      }
    }
    throw new ClassNotFoundException(className + " isn't in any HIMS app");
  }

  private static List<String> candidatePackages(Context context) {
    Set<String> result = new LinkedHashSet<>(Arrays.asList(LIKELY_PACKAGES));
    for (PackageInfo info : context.getPackageManager().getInstalledPackages(0)) {
      for (String prefix : PACKAGE_PREFIXES) {
        if (info.packageName.startsWith(prefix)) result.add(info.packageName);
      }
    }
    return new ArrayList<>(result);
  }

  private static synchronized ClassLoader loaderFor(Context context, String pkg) {
    if (loaders.containsKey(pkg)) return loaders.get(pkg);
    ClassLoader loader = null;
    try {
      loader =
          context
              .createPackageContext(
                  pkg, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY)
              .getClassLoader();
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      // Not installed, or Android won't share its code: skip it.
    }
    loaders.put(pkg, loader);
    return loader;
  }

  /** The AIDL Stub's method numbers, by method name. */
  static Map<String, Integer> transactionCodes(Class<?> stub) {
    Map<String, Integer> codes = new HashMap<>();
    for (Field f : stub.getDeclaredFields()) {
      if (!Modifier.isStatic(f.getModifiers()) || f.getType() != int.class) continue;
      if (!f.getName().startsWith("TRANSACTION_")) continue;
      try {
        f.setAccessible(true);
        codes.put(f.getName().substring("TRANSACTION_".length()), f.getInt(null));
      } catch (IllegalAccessException | RuntimeException e) {
        // Leave it out.
      }
    }
    return codes;
  }

  static boolean isReadOnlyName(String name) {
    boolean reads =
        NAMED_CHECKS.contains(name)
            || startsWithWord(name, "get")
            || startsWithWord(name, "is")
            || startsWithWord(name, "has");
    if (!reads) return false;
    if (NAMED_CHECKS.contains(name)) return true;
    // getAndClearX, isSetX and the like are left alone: check every word of the name.
    for (String word : name.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) {
      if (CHANGING_WORDS.contains(word.toLowerCase(Locale.ROOT))) return false;
    }
    return true;
  }

  private static boolean startsWithWord(String name, String word) {
    return name.length() > word.length()
        && name.startsWith(word)
        && !Character.isLowerCase(name.charAt(word.length()));
  }

  // ---- The read-only report ----

  /** Looks at every han_ service and calls its read-only methods. Run off the main thread. */
  static List<String> report(Context context) {
    List<String> out = new ArrayList<>();
    out.add("BS6 Probe braille service test, " + new java.util.Date());
    out.add("Calls only read-only methods with no arguments. Nothing is written to the cells.");
    List<String> summary = new ArrayList<>();
    // A thread per call if needed: a binder call that hangs can't be interrupted, and mustn't
    // hold up the calls after it.
    ExecutorService caller = Executors.newCachedThreadPool();
    try {
      for (String name : SERVICES) {
        out.add("");
        out.add("== " + name + " ==");
        summary.add(name + ": " + oneService(context, name, out, caller));
      }
    } finally {
      caller.shutdownNow();
    }
    List<String> result = new ArrayList<>();
    result.add(out.get(0));
    result.add(out.get(1));
    result.add("");
    result.add("== Summary ==");
    result.addAll(summary);
    result.addAll(out.subList(2, out.size()));
    return result;
  }

  /** Reports one service; returns a one-line verdict for the summary. */
  private static String oneService(
      Context context, String name, List<String> out, ExecutorService caller) {
    IBinder binder;
    String descriptor;
    try {
      binder = service(name);
      if (binder == null) {
        out.add("Not available to this app.");
        return "not available";
      }
      descriptor = binder.getInterfaceDescriptor();
    } catch (Exception e) {
      out.add("Couldn't get it: " + rootCause(e));
      return "couldn't get it";
    }
    out.add("Interface " + descriptor + ", answers: " + binder.pingBinder());

    Found iface;
    Found stub;
    try {
      iface = load(context, descriptor);
      stub = load(context, descriptor + "$Stub");
    } catch (ClassNotFoundException e) {
      out.add("Its interface classes weren't found in any HIMS app, so its methods can't be named.");
      return "reachable; interface classes not found";
    }
    out.add("Interface classes from " + stub.fromPackage);

    Map<String, Integer> codes = transactionCodes(stub.cls);
    if (codes.isEmpty()) {
      out.add("Method numbers aren't stored in the app (stripped when HIMS built it), so they show"
          + " as ?. Calls still work: the interface's own code knows them.");
    }
    List<Method> methods = new ArrayList<>(Arrays.asList(iface.cls.getDeclaredMethods()));
    methods.sort(
        Comparator.comparingInt((Method m) -> codes.getOrDefault(m.getName(), Integer.MAX_VALUE))
            .thenComparing(Method::getName));
    out.add("Methods, with their numbers:");
    for (Method m : methods) {
      Integer code = codes.get(m.getName());
      out.add("  " + (code == null ? "?" : code) + " " + signature(m));
    }

    Object proxy;
    try {
      proxy = stub.cls.getMethod("asInterface", IBinder.class).invoke(null, binder);
    } catch (Exception e) {
      out.add("Couldn't make a caller for it: " + rootCause(e));
      return "reachable; no caller";
    }
    int answered = 0;
    int refused = 0;
    int called = 0;
    out.add("Read-only calls:");
    for (Method m : methods) {
      if (m.getParameterCount() != 0 || !isReadOnlyName(m.getName())) continue;
      called++;
      String result = call(caller, proxy, m);
      if (result.startsWith("REFUSED")) refused++;
      else if (!result.startsWith("no answer") && !result.startsWith("failed")) answered++;
      out.add("  " + m.getName() + "() = " + result);
    }
    if (called == 0) out.add("  none of its methods are read-only by name, so none were called");
    return called == 0
        ? "reachable; nothing safe to call"
        : answered + " of " + called + " read-only calls answered, " + refused + " refused";
  }

  private static String call(ExecutorService caller, Object proxy, Method m) {
    Future<Object> future = caller.submit(() -> m.invoke(proxy));
    try {
      return describe(future.get(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    } catch (TimeoutException e) {
      future.cancel(true);
      return "no answer within " + CALL_TIMEOUT_MS / 1000 + " seconds";
    } catch (Exception e) {
      Throwable cause = rootCause(e);
      return cause instanceof SecurityException
          ? "REFUSED: " + cause.getMessage()
          : "failed: " + cause;
    }
  }

  private static String describe(Object value) {
    if (value == null) return "null";
    if (value instanceof IBinder) return "a binder";
    if (value.getClass().isArray()) {
      if (value instanceof int[]) return Arrays.toString((int[]) value);
      if (value instanceof byte[]) return Arrays.toString((byte[]) value);
      if (value instanceof Object[]) return Arrays.deepToString((Object[]) value);
      return value.getClass().getSimpleName();
    }
    String text = String.valueOf(value);
    return text.length() > 200 ? text.substring(0, 200) + "…" : text;
  }

  private static String signature(Method m) {
    StringBuilder sb = new StringBuilder(m.getName()).append('(');
    Class<?>[] params = m.getParameterTypes();
    for (int i = 0; i < params.length; i++) {
      if (i > 0) sb.append(", ");
      sb.append(params[i].getSimpleName());
    }
    return sb.append(") -> ").append(m.getReturnType().getSimpleName()).toString();
  }

  static Throwable rootCause(Throwable t) {
    // InvocationTargetException and ExecutionException both report what they wrap as the cause.
    while (t.getCause() != null) t = t.getCause();
    return t;
  }

  // ---- The raw key listener ----

  /**
   * Registers a callback with han_brailleinput, so raw Perkins key events come to this app as
   * well, and removes it again on {@link #close}. Events arrive on the main thread.
   */
  static final class Listener implements AutoCloseable {
    private final Object service;
    private final Object callback;
    private final Method unregister;
    private boolean closed;

    private Listener(Object service, Object callback, Method unregister) {
      this.service = service;
      this.callback = callback;
      this.unregister = unregister;
    }

    /**
     * Registers. Throws with a readable message if anything is missing or refused. Run off the
     * main thread; log gets details of each step.
     */
    static Listener register(
        Context context, Handler main, Consumer<String> onEvent, Consumer<String> log)
        throws Exception {
      IBinder binder = service(INPUT_SERVICE);
      if (binder == null) throw new IllegalStateException(INPUT_SERVICE + " isn't available");
      String descriptor = binder.getInterfaceDescriptor();
      Found iface = load(context, descriptor);
      Found stub = load(context, descriptor + "$Stub");
      Found cbIface = load(context, CALLBACK);
      Found cbStub = load(context, CALLBACK + "$Stub");
      log.accept("Interface classes from " + stub.fromPackage + " and " + cbStub.fromPackage);

      Integer responseCode = transactionCodes(cbStub.cls).get("onResponse");
      if (responseCode == null) {
        // HIMS's build strips the number constants out of its apps. AIDL numbers methods from
        // FIRST_CALL_TRANSACTION in the order they're declared, so an interface's only method is
        // always number 1.
        Method[] declared = cbIface.cls.getDeclaredMethods();
        if (declared.length != 1 || !declared[0].getName().equals("onResponse")) {
          throw new IllegalStateException(
              "the callback's method numbers aren't in the app, and it has "
                  + declared.length + " methods, so onResponse's number can't be worked out");
        }
        responseCode = IBinder.FIRST_CALL_TRANSACTION;
        log.accept("onResponse's number isn't stored in the app; it's the callback's only method,"
            + " so it is number " + responseCode);
      }
      String cbDescriptor = descriptorOf(cbStub.cls, cbIface.cls);
      log.accept("Callback " + cbDescriptor + ", onResponse is number " + responseCode);

      RawCallback raw = new RawCallback(cbDescriptor, responseCode, main, onEvent);
      Object callback = cbStub.cls.getMethod("asInterface", IBinder.class).invoke(null, raw);
      Object service = stub.cls.getMethod("asInterface", IBinder.class).invoke(null, binder);
      Method registerMethod = iface.cls.getMethod("registerCallback", cbIface.cls);
      Method unregisterMethod = iface.cls.getMethod("unregisterCallback", cbIface.cls);
      try {
        registerMethod.invoke(service, callback);
      } catch (InvocationTargetException e) {
        Throwable cause = rootCause(e);
        throw new IllegalStateException(
            (cause instanceof SecurityException ? "registering was refused: " : "registering failed: ")
                + cause, cause);
      }
      return new Listener(service, callback, unregisterMethod);
    }

    /** Removes the callback. Safe to call more than once, and from any thread. */
    @Override
    public synchronized void close() {
      if (closed) return;
      closed = true;
      try {
        unregister.invoke(service, callback);
      } catch (Exception e) {
        // The service went away or refused; when this app exits Android drops the callback.
      }
    }

    private static String descriptorOf(Class<?> stub, Class<?> iface) {
      for (Class<?> c : new Class<?>[] {stub, iface}) {
        try {
          Field f = c.getDeclaredField("DESCRIPTOR");
          f.setAccessible(true);
          Object value = f.get(null);
          if (value instanceof String) return (String) value;
        } catch (ReflectiveOperationException | RuntimeException e) {
          // Try the next.
        }
      }
      return iface.getName();
    }
  }

  /**
   * Receives onResponse(int, int, String) calls from the input service. It answers false,
   * meaning "not handled here", so the BrailleSense carries on as normal.
   */
  private static final class RawCallback extends Binder {
    private final String descriptor;
    private final int responseCode;
    private final Handler main;
    private final Consumer<String> onEvent;

    RawCallback(String descriptor, int responseCode, Handler main, Consumer<String> onEvent) {
      this.descriptor = descriptor;
      this.responseCode = responseCode;
      this.main = main;
      this.onEvent = onEvent;
      // No local object, so the Stub wraps this binder in its Proxy.
      attachInterface(null, descriptor);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      if (code == responseCode) {
        String event;
        try {
          data.enforceInterface(descriptor);
          int a = data.readInt();
          int b = data.readInt();
          String text = data.readString();
          event = String.format(Locale.ROOT, "onResponse(%d, 0x%x, %s)", a, b,
              text == null ? "null" : "\"" + text + "\"");
        } catch (RuntimeException e) {
          event = "onResponse that couldn't be read: " + e;
        }
        String delivered = event;
        main.post(() -> onEvent.accept(delivered));
        if (reply != null) {
          reply.writeNoException();
          reply.writeInt(0); // false: not handled here
        }
        return true;
      }
      if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
        int size = data.dataSize();
        main.post(() -> onEvent.accept("unknown callback number " + code + ", " + size + " bytes"));
        if (reply != null) reply.writeNoException();
        return true;
      }
      return super.onTransact(code, data, reply, flags);
    }
  }
}
