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

  /** A usable copy of an AIDL interface: its methods, and a way to wrap a binder in it. */
  static final class Aidl {
    final Class<?> iface;
    final Method wrap; // static (IBinder) -> iface, normally Stub.asInterface
    final String fromPackage;

    Aidl(Class<?> iface, Method wrap, String fromPackage) {
      this.iface = iface;
      this.wrap = wrap;
      this.fromPackage = fromPackage;
    }

    Object wrap(IBinder binder) throws ReflectiveOperationException {
      return wrap.invoke(null, binder);
    }
  }

  /**
   * Finds a complete copy of an AIDL interface in the HIMS apps. HIMS's build strips what each
   * app doesn't use, so some apps carry an empty interface or a Stub without asInterface; those
   * are skipped and listed in notes, and the search goes on to the next app.
   */
  static Aidl findAidl(Context context, String descriptor, List<String> notes) {
    for (String pkg : candidatePackages(context)) {
      ClassLoader loader = loaderFor(context, pkg);
      if (loader == null) continue;
      Class<?> iface;
      try {
        iface = Class.forName(descriptor, false, loader);
      } catch (ClassNotFoundException | LinkageError e) {
        continue;
      }
      int methods;
      Method wrap = null;
      try {
        methods = iface.getDeclaredMethods().length;
        Class<?> stub = Class.forName(descriptor + "$Stub", false, loader);
        wrap = binderWrapper(stub, iface);
      } catch (ClassNotFoundException | LinkageError e) {
        methods = safeMethodCount(iface);
      }
      if (methods > 0 && wrap != null) {
        notes.add(pkg + ": complete copy, " + methods + " methods");
        return new Aidl(iface, wrap, pkg);
      }
      notes.add(pkg + ": stripped copy (" + methods + " methods"
          + (wrap == null ? ", no way to wrap a connection" : "") + "), skipped");
    }
    return null;
  }

  private static int safeMethodCount(Class<?> c) {
    try {
      return c.getDeclaredMethods().length;
    } catch (LinkageError e) {
      return 0;
    }
  }

  /** The Stub's static method that wraps a binder, whatever the build renamed it to. */
  private static Method binderWrapper(Class<?> stub, Class<?> iface) {
    try {
      Method m = stub.getMethod("asInterface", IBinder.class);
      if (Modifier.isStatic(m.getModifiers())) return m;
    } catch (NoSuchMethodException e) {
      // Renamed or removed: look for it by shape.
    }
    for (Method m : stub.getDeclaredMethods()) {
      if (Modifier.isStatic(m.getModifiers())
          && m.getParameterCount() == 1
          && m.getParameterTypes()[0] == IBinder.class
          && iface.isAssignableFrom(m.getReturnType())) {
        m.setAccessible(true);
        return m;
      }
    }
    return null;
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

    List<String> notes = new ArrayList<>();
    Aidl aidl = findAidl(context, descriptor, notes);
    if (!notes.isEmpty()) {
      out.add("Copies of its interface in HIMS apps:");
      for (String note : notes) out.add("  " + note);
    }
    if (aidl == null) {
      out.add(notes.isEmpty()
          ? "Its interface classes weren't found in any HIMS app, so its methods can't be named."
          : "No HIMS app has a complete copy, so its methods can't be named or called.");
      return notes.isEmpty() ? "reachable; interface not found" : "reachable; only stripped copies";
    }
    out.add("Using the copy from " + aidl.fromPackage);
    Map<String, Integer> codes = new HashMap<>();
    try {
      codes = transactionCodes(Class.forName(descriptor + "$Stub", false, aidl.iface.getClassLoader()));
    } catch (ClassNotFoundException | LinkageError e) {
      // No numbers then.
    }
    if (codes.isEmpty()) {
      out.add("Method numbers aren't stored in the app (stripped when HIMS built it), so they show"
          + " as ?. Calls still work: the interface's own code knows them.");
    }
    Map<String, Integer> finalCodes = codes;
    List<Method> methods = new ArrayList<>(Arrays.asList(aidl.iface.getDeclaredMethods()));
    methods.sort(
        Comparator.comparingInt((Method m) -> finalCodes.getOrDefault(m.getName(), Integer.MAX_VALUE))
            .thenComparing(Method::getName));
    out.add("Methods, with their numbers:");
    for (Method m : methods) {
      Integer code = codes.get(m.getName());
      out.add("  " + (code == null ? "?" : code) + " " + signature(m));
    }

    Object proxy;
    try {
      proxy = aidl.wrap(binder);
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
      List<String> notes = new ArrayList<>();
      Aidl aidl = findAidl(context, descriptor, notes);
      for (String note : notes) log.accept("  " + note);
      if (aidl == null) throw new IllegalStateException("no HIMS app has a complete copy of " + descriptor);
      log.accept("Using the input service interface from " + aidl.fromPackage);

      Method registerMethod = oneArgMethod(aidl.iface, "registerCallback");
      Method unregisterMethod = oneArgMethod(aidl.iface, "unregisterCallback");
      if (registerMethod == null || unregisterMethod == null) {
        throw new IllegalStateException("that copy has no registerCallback and unregisterCallback");
      }
      // The callback type registerCallback takes, from the same app, so the types match.
      Class<?> cbIface = registerMethod.getParameterTypes()[0];

      // HIMS's build strips AIDL's method-number constants. AIDL numbers methods from
      // FIRST_CALL_TRANSACTION in declaration order, and the callback's only method is
      // onResponse(int, int, String) (docs/service-interfaces.md), so it is number 1.
      Integer responseCode = null;
      Class<?> cbStub = null;
      try {
        cbStub = Class.forName(cbIface.getName() + "$Stub", false, cbIface.getClassLoader());
        responseCode = transactionCodes(cbStub).get("onResponse");
      } catch (ClassNotFoundException | LinkageError e) {
        // Use the number from the docs.
      }
      if (responseCode == null) {
        Method[] declared = cbIface.getDeclaredMethods();
        if (declared.length > 1) {
          throw new IllegalStateException("the callback has " + declared.length
              + " methods and no stored numbers, so onResponse's number can't be worked out");
        }
        responseCode = IBinder.FIRST_CALL_TRANSACTION;
        log.accept("onResponse is the callback's only method, so it is number " + responseCode);
      }
      String cbDescriptor = cbStub == null ? cbIface.getName() : descriptorOf(cbStub, cbIface);
      log.accept("Callback " + cbDescriptor + ", onResponse is number " + responseCode);

      RawCallback raw = new RawCallback(cbDescriptor, responseCode, main, onEvent);
      // The service only needs the callback's binder (asBinder), so a stand-in object of the
      // callback type does, whatever the build stripped from the real Stub.
      Object callback = callbackStandIn(cbIface, raw);
      Object service = aidl.wrap(binder);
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

    private static Method oneArgMethod(Class<?> iface, String name) {
      for (Method m : iface.getMethods()) {
        if (m.getName().equals(name) && m.getParameterCount() == 1) return m;
      }
      return null;
    }

    /** An object of the callback's interface type whose asBinder() is our own binder. */
    private static Object callbackStandIn(Class<?> cbIface, IBinder raw) {
      return java.lang.reflect.Proxy.newProxyInstance(
          cbIface.getClassLoader(),
          new Class<?>[] {cbIface},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "asBinder":
                return raw;
              case "equals":
                return args != null && args.length == 1 && proxy == args[0];
              case "hashCode":
                return System.identityHashCode(proxy);
              case "toString":
                return "BS6 Probe braille listener";
              default:
                // Never called here: HIMS calls the callback through its binder.
                return defaultValue(method.getReturnType());
            }
          });
    }

    private static Object defaultValue(Class<?> type) {
      if (type == boolean.class) return false;
      if (type == int.class) return 0;
      if (type == long.class) return 0L;
      if (type == short.class) return (short) 0;
      if (type == byte.class) return (byte) 0;
      if (type == char.class) return (char) 0;
      if (type == float.class) return 0f;
      if (type == double.class) return 0d;
      return null;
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
