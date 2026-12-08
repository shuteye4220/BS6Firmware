package io.github.shuteye4220.bs6probe;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Talks to the HIMS braille system services (han_brailleinput, han_cellout and the rest).
 *
 * <p>The method names and their transaction numbers were read from the BrailleSense's own
 * framework code (see docs/service-interfaces.md); the tables below are copied from there. The
 * probe makes binder calls directly from those numbers — the standard AIDL wire format:
 * writeInterfaceToken, transact, readException, read the result — so it never needs HIMS's
 * framework classes, which Android hides from apps.
 *
 * <p>Safety: {@link #report} transacts ONLY the numbers in each service's read-only table below.
 * Those are the argument-free getters (get.../is.../check...); every method that writes, controls
 * hardware or takes arguments is in a separate "other methods" list that is shown but NEVER
 * transacted. {@link Listener} is the one thing that changes state: it calls registerCallback and
 * always calls unregisterCallback to undo it, and answers keys "handled" only if asked to.
 */
final class HanServices {

  /** One method of an interface: its transaction number, Java signature, and (for getters) return kind. */
  private static final class Method {
    final int code;
    final String signature;
    final char ret; // for read-only methods: Z boolean, I int, S String, T String[]; else 0

    Method(int code, String signature, char ret) {
      this.code = code;
      this.signature = signature;
      this.ret = ret;
    }

    Method(int code, String signature) {
      this(code, signature, (char) 0);
    }
  }

  /** One HIMS system service: its ServiceManager name, interface descriptor, and methods. */
  private static final class Service {
    final String name;
    final String descriptor;
    final Method[] readOnly; // transacted, in order
    final Method[] other; // shown only, never transacted

    Service(String name, String descriptor, Method[] readOnly, Method[] other) {
      this.name = name;
      this.descriptor = descriptor;
      this.readOnly = readOnly;
      this.other = other;
    }
  }

  // ---- The verified interfaces (from docs/service-interfaces.md). ----

  private static final Service BRAILLE_INPUT =
      new Service(
          "han_brailleinput",
          "com.jawon.han.input.IHanBrailleInputService",
          new Method[] {
            new Method(13, "checkTTSStopFlag() -> boolean", 'Z'),
            new Method(18, "checkUpgradeStatus() -> boolean", 'Z'),
            new Method(20, "getLoadingCompleteStatus() -> int", 'I'),
            new Method(22, "is6DotMode() -> boolean", 'Z'),
            new Method(25, "getJpnInputMode() -> int", 'I'),
            new Method(27, "getJpnDialogState() -> int", 'I'),
            new Method(28, "getMacroPeriod() -> int", 'I'),
          },
          new Method[] {
            new Method(1, "injectKey(int, int, int)"),
            new Method(2, "playMacro(String)"),
            new Method(3, "registerCallback(IHanBrailleInputServiceCallback)"),
            new Method(4, "unregisterCallback(IHanBrailleInputServiceCallback)"),
            new Method(5, "printEmulatorLcd(Bitmap)"),
            new Method(6, "lockSystemKey()"),
            new Method(7, "releaseSystemKey()"),
            new Method(8, "lockHomeKey()"),
            new Method(9, "unlockHomeKey()"),
            new Method(10, "setAvailableSystemKey(int[])"),
            new Method(11, "setKey2StopTTS(int[])"),
            new Method(12, "eraseTTSStopFlag()"),
            new Method(14, "powerOff()"),
            new Method(15, "powerOffAppResponse()"),
            new Method(16, "appLoadingComplete()"),
            new Method(17, "setUpgradeStatus(boolean)"),
            new Method(19, "setAtlasFrequency(int) -> int"),
            new Method(21, "set6DotMode(boolean)"),
            new Method(23, "setJpnComposingText(String)"),
            new Method(24, "setJpnInputMode(int)"),
            new Method(26, "setJpnDialogState(int)"),
            new Method(29, "setMacroPeriod(int)"),
            new Method(30, "setMacroDelayInputMode(boolean)"),
            new Method(31, "updateScanChipFirmware(byte[]) -> int"),
            new Method(32, "setProductionMode(int) -> int"),
          });

  private static final Service CELL_OUT =
      new Service(
          "han_cellout",
          "com.jawon.han.output.IHanCellOutService",
          new Method[] {
            new Method(13, "getCurrentCellLine() -> int", 'I'),
            new Method(14, "getTotalCellLine() -> int", 'I'),
          },
          new Method[] {
            new Method(1, "useCellOut(boolean)"),
            new Method(2, "printCell(String, boolean)"),
            new Method(3, "printCellCursor(String, int, int)"),
            new Method(4, "registerCallback(IHanCellOutServiceCallback)"),
            new Method(5, "unregisterCallback(IHanCellOutServiceCallback)"),
            new Method(6, "processScrollKey(int) -> boolean"),
            new Method(7, "printCellDirect(byte[])"),
            new Method(8, "setPreviewOption(String, int)"),
            new Method(9, "startCursorPos(int) -> boolean"),
            new Method(10, "startCursorRange(int, int) -> boolean"),
            new Method(11, "setCursorType(int) -> boolean"),
            new Method(12, "setCursorBlinkOn(boolean)"),
            new Method(15, "setCurrentCellLine(int) -> boolean"),
            new Method(16, "setTerminalScreenReaderCell(boolean)"),
          });

  private static final Service LCD_OUT =
      new Service(
          "han_lcdout",
          "com.jawon.han.output.IHanLcdOutService",
          new Method[] {},
          new Method[] {
            new Method(1, "registerCallback(IHanLcdOutServiceCallback)"),
            new Method(2, "unregisterCallback(IHanLcdOutServiceCallback)"),
            new Method(3, "print(String)"),
            new Method(4, "setPreviewOption(String, int)"),
          });

  private static final Service BEEP =
      new Service(
          "han_beep",
          "com.jawon.han.output.IHanBeepService",
          new Method[] {},
          new Method[] {
            new Method(1, "playBeep(int)"), new Method(2, "playTone()"),
          });

  private static final Service DEVICE_CONTROL =
      new Service(
          "han_devicecontrol",
          "com.jawon.han.util.IHanDeviceControlService",
          new Method[] {
            new Method(1, "isVoiceTriggerSupported() -> boolean", 'Z'),
            new Method(3, "isVoiceTriggerEnabled() -> boolean", 'Z'),
            new Method(5, "getSwLock() -> boolean", 'Z'),
            new Method(11, "isSppBtEnabled() -> int", 'I'),
            new Method(13, "getUSBLanMacAddress() -> String", 'S'),
            new Method(14, "getUSBConnectionStatus() -> int", 'I'),
            new Method(17, "getDeviceType() -> String", 'S'),
            new Method(18, "getOTGConnectionStatus() -> int", 'I'),
            new Method(19, "getSysWakeupReason() -> int", 'I'),
            new Method(20, "getCTSVersion() -> int", 'I'),
            new Method(21, "getSysBoardID() -> int", 'I'),
            new Method(28, "isUsbSerEnabled() -> int", 'I'),
          },
          new Method[] {
            new Method(2, "enableVoiceTrigger(boolean)"),
            new Method(4, "setSwLock(boolean) -> boolean"),
            new Method(6, "enableUSB(boolean)"),
            new Method(7, "enableSppBT() -> int"),
            new Method(8, "disableSppBT()"),
            new Method(9, "readSppBT(byte[]) -> int"),
            new Method(10, "writeSppBT(byte[]) -> int"),
            new Method(12, "initialize_H532Bioctl()"),
            new Method(15, "shellCommand(String) -> int"),
            new Method(16, "setLanguageProperties(int)"),
            new Method(22, "setH532BProductionMode(int) -> int"),
            new Method(23, "setH532BKeyscanCheckMode(int) -> int"),
            new Method(24, "enableUsbSer() -> int"),
            new Method(25, "disableUsbSer()"),
            new Method(26, "readUsbSerial(byte[]) -> int"),
            new Method(27, "writeUsbSerial(byte[]) -> int"),
          });

  private static final Service NETWORK =
      new Service(
          "han_network",
          "com.jawon.han.util.IHanNetworkService",
          new Method[] {
            new Method(4, "getSharedList() -> String[]", 'T'),
          },
          new Method[] {
            new Method(1, "shareFolder(String, String) -> boolean"),
            new Method(2, "unshareFolder(String) -> boolean"),
            new Method(3, "isSharedFolder(String) -> boolean"),
          });

  private static final Service[] SERVICES = {
    BRAILLE_INPUT, CELL_OUT, LCD_OUT, BEEP, DEVICE_CONTROL, NETWORK,
  };

  // The input service's key callback: registerCallback is number 3, unregister 4, and the
  // callback's onResponse(int, int, String) is number 1 (docs/service-interfaces.md).
  private static final int REGISTER_CALLBACK = 3;
  private static final int UNREGISTER_CALLBACK = 4;
  private static final String CALLBACK_DESCRIPTOR =
      "com.jawon.han.input.IHanBrailleInputServiceCallback";
  private static final int ON_RESPONSE = 1;

  private static final long CALL_TIMEOUT_MS = 3000;

  private HanServices() {}

  static IBinder service(String name) throws ReflectiveOperationException {
    Class<?> sm = Class.forName("android.os.ServiceManager");
    return (IBinder) sm.getMethod("checkService", String.class).invoke(null, name);
  }

  // ---- The read-only report ----

  /** Looks at every han_ service and calls its read-only methods. Run off the main thread. */
  static List<String> report(Context context) {
    List<String> out = new ArrayList<>();
    out.add("BS6 Probe braille service test, " + new java.util.Date());
    out.add("Method numbers are from the device's own framework (see service-interfaces.md). Only"
        + " the argument-free getters are called; every other method is shown but never called.");
    List<String> summary = new ArrayList<>();
    for (Service s : SERVICES) {
      out.add("");
      out.add("== " + s.name + " (" + s.descriptor + ") ==");
      summary.add(s.name + ": " + oneService(s, out));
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

  private static String oneService(Service s, List<String> out) {
    IBinder binder;
    try {
      binder = service(s.name);
    } catch (Exception e) {
      out.add("Couldn't get it: " + rootCause(e));
      return "couldn't get it";
    }
    if (binder == null) {
      out.add("Not available to this app.");
      return "not available";
    }
    String descriptor;
    try {
      descriptor = binder.getInterfaceDescriptor();
    } catch (RemoteException e) {
      descriptor = "(couldn't read)";
    }
    out.add("Answers: " + binder.pingBinder() + ", interface reported as " + descriptor);

    if (s.other.length > 0) {
      out.add("Methods shown but never called (they write, control hardware or take arguments):");
      for (Method m : s.other) out.add("  " + m.code + " " + m.signature);
    }
    if (s.readOnly.length == 0) {
      out.add("No argument-free getters to call.");
      return "reachable; nothing read-only to call";
    }

    out.add("Read-only calls:");
    int answered = 0;
    int refused = 0;
    for (Method m : s.readOnly) {
      String result = call(binder, s.descriptor, m);
      if (result.startsWith("REFUSED")) refused++;
      else if (!result.startsWith("no answer") && !result.startsWith("failed")) answered++;
      out.add("  " + m.code + " " + m.signature + " = " + result);
    }
    return answered + " of " + s.readOnly.length + " getters answered"
        + (refused > 0 ? ", " + refused + " refused" : "");
  }

  /** One argument-free read-only call, decoded by its return kind. On its own thread, timed. */
  private static String call(IBinder binder, String descriptor, Method m) {
    final String[] box = new String[1];
    Thread t =
        new Thread(
            () -> {
              Parcel data = Parcel.obtain();
              Parcel reply = Parcel.obtain();
              try {
                data.writeInterfaceToken(descriptor);
                binder.transact(m.code, data, reply, 0);
                reply.readException();
                box[0] = readResult(reply, m.ret);
              } catch (Throwable e) {
                Throwable cause = rootCause(e);
                box[0] =
                    cause instanceof SecurityException
                        ? "REFUSED: " + cause.getMessage()
                        : "failed: " + cause;
              } finally {
                reply.recycle();
                data.recycle();
              }
            },
            "call-" + m.code);
    t.start();
    try {
      t.join(CALL_TIMEOUT_MS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (t.isAlive()) return "no answer within " + CALL_TIMEOUT_MS / 1000 + " seconds";
    return box[0] == null ? "no result" : box[0];
  }

  private static String readResult(Parcel reply, char ret) {
    switch (ret) {
      case 'Z':
        return reply.readInt() != 0 ? "true" : "false";
      case 'I':
        return Integer.toString(reply.readInt());
      case 'S':
        return quote(reply.readString());
      case 'T':
        return Arrays.toString(reply.createStringArray());
      default:
        return "(no value)";
    }
  }

  private static String quote(String s) {
    return s == null ? "null" : "\"" + s + "\"";
  }

  static Throwable rootCause(Throwable t) {
    while (t.getCause() != null && t.getCause() != t) t = t.getCause();
    return t;
  }

  // ---- The raw key listener ----

  /**
   * Decides whether to answer a key "handled". Called on a binder thread as each key arrives, so it
   * must be quick. chord is 0 if the event carries none.
   */
  interface KeyTaker {
    boolean shouldTake(int type, int chord);
  }

  /**
   * Registers a callback with han_brailleinput so raw Perkins key events come to this app too, and
   * removes it again on {@link #close}. Events arrive on the main thread.
   */
  static final class Listener implements AutoCloseable {
    private final IBinder service;
    private final String descriptor;
    private final RawCallback callback;
    private boolean closed;

    private Listener(IBinder service, String descriptor, RawCallback callback) {
      this.service = service;
      this.descriptor = descriptor;
      this.callback = callback;
    }

    /** Registers. Throws with a readable message if the service is missing or refuses. */
    static Listener register(
        Context context,
        android.os.Handler main,
        Consumer<String> onEvent,
        Consumer<String> log)
        throws Exception {
      return register(context, main, onEvent, log, null);
    }

    /** As above, answering "handled" for the keys taker chooses; none if it's null. */
    static Listener register(
        Context context,
        android.os.Handler main,
        Consumer<String> onEvent,
        Consumer<String> log,
        KeyTaker taker)
        throws Exception {
      IBinder binder = service(BRAILLE_INPUT.name);
      if (binder == null) throw new IllegalStateException(BRAILLE_INPUT.name + " isn't available");
      String descriptor = binder.getInterfaceDescriptor();
      log.accept("Service " + descriptor + ", registerCallback is number " + REGISTER_CALLBACK
          + ", onResponse is number " + ON_RESPONSE + " (from the device's framework).");

      RawCallback cb = new RawCallback(main, onEvent, taker);
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(descriptor);
        data.writeStrongBinder(cb);
        binder.transact(REGISTER_CALLBACK, data, reply, 0);
        reply.readException();
      } catch (Throwable e) {
        Throwable cause = rootCause(e);
        throw new IllegalStateException(
            (cause instanceof SecurityException ? "registering was refused: " : "registering failed: ")
                + cause,
            cause);
      } finally {
        reply.recycle();
        data.recycle();
      }
      return new Listener(binder, descriptor, cb);
    }

    /** Removes the callback. Safe to call more than once, and from any thread. */
    @Override
    public synchronized void close() {
      if (closed) return;
      closed = true;
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(descriptor);
        data.writeStrongBinder(callback);
        service.transact(UNREGISTER_CALLBACK, data, reply, 0);
        reply.readException();
      } catch (Throwable e) {
        // The service went away or refused; when this app exits Android drops the callback anyway.
      } finally {
        reply.recycle();
        data.recycle();
      }
    }
  }

  /**
   * Receives onResponse(int, int, String) from the input service. It answers false, meaning
   * "not handled here", so the BrailleSense carries on as normal, unless a {@link KeyTaker} says to
   * answer true.
   */
  private static final class RawCallback extends Binder {
    private final android.os.Handler main;
    private final Consumer<String> onEvent;
    private final KeyTaker taker;

    RawCallback(android.os.Handler main, Consumer<String> onEvent, KeyTaker taker) {
      this.main = main;
      this.onEvent = onEvent;
      this.taker = taker;
      attachInterface(null, CALLBACK_DESCRIPTOR);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      if (code == ON_RESPONSE) {
        String event;
        boolean taken = false;
        try {
          data.enforceInterface(CALLBACK_DESCRIPTOR);
          int a = data.readInt();
          int b = data.readInt();
          String text = data.readString();
          taken = taker != null && taker.shouldTake(a, chordOf(text));
          event =
              String.format(
                  Locale.ROOT,
                  "onResponse(%d, 0x%x, %s)",
                  a,
                  b,
                  text == null ? "null" : "\"" + text + "\"")
                  + (taken ? ", answered handled" : "");
        } catch (RuntimeException e) {
          event = "onResponse that couldn't be read: " + e;
        }
        String delivered = event;
        main.post(() -> onEvent.accept(delivered));
        if (reply != null) {
          reply.writeNoException();
          reply.writeInt(taken ? 1 : 0); // boolean: whether it was handled here
        }
        return true;
      }
      return super.onTransact(code, data, reply, flags);
    }

    /** The chord bitmask in a key event's text, "keycode meta chord"; 0 if there is none. */
    private static int chordOf(String text) {
      if (text == null) return 0;
      String[] parts = text.trim().split(" ");
      if (parts.length < 3) return 0;
      try {
        return Integer.parseInt(parts[2]);
      } catch (NumberFormatException e) {
        return 0;
      }
    }
  }
}
