# BS6 Probe

A small Android app for the BrailleSense 6 mini that reports what its braille stack exposes to an
ordinary, unprivileged app. It answers open question 2 in [docs/next-steps.md](../docs/next-steps.md):
can a third-party app reach the HIMS services, or are they locked to HIMS's own signed apps? That
decides whether a Backtalk braille display bridge (or a Linux chroot bridge) is possible without root.

## Install

Download the latest build on the BrailleSense:

https://github.com/shuteye4220/bs6firmware/releases/download/probe-latest/bs6-probe.apk

Allow installing from your browser or file manager when Android asks. Each build installs over the
last one.

## Use

Open **BS6 Probe**, press **Run probe**, then **Share report** or **Save report to Downloads**. The
summary is at the top of the report.

## What it checks

- HIMS/SELVAS packages: whether they're system, privileged or platform-signed, their signing
  certificate, and the permissions they declare and how strongly they're protected.
- Every service, exported receiver and exported provider in them: who may use it, and the intent
  actions in the manifest, which often name the interface.
- Connections: it binds each exported service **that is already running** and asks for its
  interface name (`IHanBrailleInputService`, `IDotPadLineInterface`, …).
- System services, the `/dev/brlkey_*` nodes and other device nodes, input devices (whether the
  Perkins keys appear as a normal keyboard), screen readers, the current keyboard, and whether
  Backtalk is installed.

## Key tests

The key tests answer a second question: **how do the BrailleSense keys reach an ordinary app?**
That decides whether audio games (for example in VoxDeck) can be played with the Perkins keyboard.
The probe found that the Perkins keyboard isn't an Android input device, so its keys reach apps
only as HIMS converts them.

Each test opens a key test area that catches every key press and keyboard action and logs it.
Apps ask for keys in different ways, and the BrailleSense may treat each differently:

1. **Plain keys, no keyboard connection**: like a view that only handles key events.
2. **Raw keyboard connection (TYPE_NULL)**: what many game and terminal views ask for; keyboards
   are expected to send key events rather than text.
3. **Text keyboard connection**: like a text field. Shows whether chords arrive as typed text.
4. **Raw braille key listener**: plain keys, plus a key callback registered with
   `han_brailleinput`, so the raw Perkins events show beside the Android keys they turn into.
   It asks before starting; see below.

### Spoken guide

With **Guide me through key tests with spoken prompts** on (the default), the test talks you
through it: "3 of 24. Space with dot 1." Press that key or chord once and wait. The guide says what
arrived ("Got dpad up") or "Nothing arrived", and moves on. If your BrailleSense doesn't have a key,
just wait about seven seconds and it moves on. The test ends by itself.

The guide covers Space, Enter and Backspace, Space with dots 1, 4, 3 and 6, three holds (Space
with dot 4, the letter a, and Space, each held about two seconds, to see whether held keys repeat;
each result says how many events came and over how long), the common Space
chords, letters, a number, the keys either side of the space bar, the panning buttons at the
ends of the display, and F1 to F4. The log starts with a **Results** list:
one line per prompt with what it produced, followed by every event in detail.

Presses made while a prompt is still being spoken aren't counted, so a late or repeated press
can't shift the results onto the wrong prompt. Keys that may open a BrailleSense menu (F1 to F4)
come last. If a key takes you out of the test, it pauses: come back with Escape or Back and it
records that key as "left the test" and carries on. (Key test 4 is the exception: leaving ends it,
so the listener is never left registered.)

Each key's chord is decoded from HIMS's scan code, which holds one bit per key in keyboard order
(7 3 2 1 Space 4 5 6 8), and the guide says it back ("Got dpad right, from space dots 6"). The
bits for Space and all eight dots are confirmed.

### What the BS6 mini does (firmware R04_20230912, HIMS screen reader on)

- **With a raw keyboard connection (key test 2)**, the HIMS braille keyboard sends real keys:
  Space+1, 4, 3 and 6 are the arrows, dot 8 is Enter, dot 7 Backspace, Space+1-3 Home, and letters
  and numbers are their keys. This is what a game window needs.
- **Without one (key test 1)**, the screen reader keeps the arrows for its own navigation and turns
  Enter into a click.
- **With a text keyboard connection (key test 3)**, which is what VoxDeck's on-screen keyboard
  opens, the braille keyboard keeps the press of every letter, number and arrow: only Space
  (typed as text), Enter and Backspace work, and the app sees just the key releases.
- In all of them, Space+1-5 (e) and F4 arrive as Back from the system, F1 opens a BrailleSense menu, F2 is
  an unnamed key (scan 0x80000), and Space+1-2, 1-2-3, 4-5-6, 7-8, Space+7 and Space+8 don't reach
  the app. Tab (F3 or Space+4-5) doesn't either: the system seems to use it to move focus.

The HIMS screen reader keeps some chords for itself, Enter among them, and acts on the focused
item instead of passing a key. The test area accepts those actions and logs them as "screen
reader action click" and so on, so a chord the screen reader turns into an action no longer looks
like nothing.

With the guide off, each key that arrives is spoken (if **Speak each key** is on), and Back twice
quickly ends the test.

### The raw braille listener (key test 4)

This is the only test that asks a HIMS service to change anything: it registers a key callback,
so han_brailleinput sends key events to the probe as well. The callback answers "not handled", so
the BrailleSense should carry on as normal. It is removed when the test ends, and after six minutes
at the latest; Android also drops it if the probe closes. If the keys behave oddly
afterwards, restart the BrailleSense by holding the power button.

## Package name test

On the BrailleSense 7, HIMS's screen reader is
[reported](https://github.com/emassey0135/braillesense-sdk/blob/main/docs/DEVICE.md) to leave the
braille keys alone in any app whose package name starts `com.extra.han.`. If the BS6 does the same,
renaming VoxDeck could stop the screen reader acting on keys meant for a game. But it may also stop
the screen reader working VoxDeck's menus, so the test checks both.

The probe is built under two names, and the same test runs in each:

- **BS6 Probe** (`io.github.shuteye4220.bs6probe`): press **Package name test**.
- **BS6 Probe Renamed** (`com.extra.han.bs6probe`): opening it starts the test.
  Download: https://github.com/shuteye4220/bs6firmware/releases/download/probe-latest/bs6-probe-renamed.apk

It's spoken by the probe throughout, takes about four minutes, and saves `bs6-nametest-normal-…` or
`bs6-nametest-renamed-…` to Downloads. F4 three times quickly stops it.

| Part | What it does | What it shows |
|---|---|---|
| 1 | Ten keys, with the key callback answering "not handled", as VoxDeck does now | More keys left alone in the renamed app than the normal one: the name works. |
| 2 | The same keys, answered "handled" | Keys taken by the probe alone in the **normal** app: VoxDeck can be fixed without renaming. |
| 3 | Three ordinary buttons, no callback | The screen reader acts on them in the normal app but not the renamed one: renaming would break VoxDeck's menus. |

The callback is registered only while the test is in front. It answers "handled" only in part 2,
only for dots and Space, and for four minutes at most; the function keys and Space+1-3-5-6 always
stay with the BrailleSense. The probe can't hear the screen reader, so note whether it read the
buttons in part 3. Uninstall BS6 Probe Renamed when you're done.

## Braille service test

The probe found that an ordinary app can look up the HIMS braille system services
(`han_brailleinput`, `han_cellout`, `han_lcdout`, `han_beep`, `han_devicecontrol`, `han_network`).
This test finds out whether they accept calls. For each one it:

- loads the service's interface classes from a HIMS app that ships them, without running their
  code, and lists every method with its exact number;
- calls only methods that take nothing and whose names say they read something (get…, is…, has…,
  and `checkUpgradeStatus` / `checkTTSStopFlag`), never one with a word like set, erase, update,
  power, inject, lock, play or register anywhere in its name;
- reports each answer, or **REFUSED** with the service's reason.

Nothing is written to the braille cells or the LCD.

## Framework export

On the BS6 mini, HIMS's han_ service interfaces turned out to live in the system framework
rather than in any app, and Android hides the non-public parts of framework classes from apps, so
the braille service test can't see their methods. **Save HIMS framework files for analysis**
reads the framework files (ordinary system files every app can read), finds the dex code that
mentions `com/jawon/han`, and saves just those parts as `bs6-han-framework-….zip` in Downloads.
Their method lists and numbers can then be read off the device, and matching interface
definitions written into the probe. Nothing on the device is changed.

## Reports

Every report and key test log is saved to **Downloads** as soon as it appears (named
`bs6-probe-…`, `bs6-services-…` or `bs6-keytest…`), so running another test never loses one.
**Share report** sends the one on screen.

## What it never does

Run probe and key tests 1 to 3 only look. The probe doesn't start services, open device nodes,
change settings or use the network (it has no internet permission); asking a connected service for
its interface name is the furthest it goes. The key tests swallow every key while they run, so no
press does anything. The braille service test calls only read-only methods, as above. Key test 4 and
the package name test register and remove one key callback; BS6 Probe asks you first, and opening BS6
Probe Renamed starts its test.

## Signing

`probe-debug.keystore` (password `android`) is a public key used only so every build has the same
signature and installs as an update. It protects nothing; don't use it for anything else.
