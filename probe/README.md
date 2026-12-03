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

Each test opens a key test area that catches every key press and keyboard action and logs it.
With **Speak each key during key tests** on, each key that arrives is spoken with text-to-speech,
so you hear straight away which presses got through. Press **Back twice quickly** to finish; the
log appears in the list like a probe report, ready to save or share. Home also ends a test.

Apps ask for keys in three ways, and the BrailleSense may treat each differently:

1. **Plain keys, no keyboard connection**: like a view that only handles key events.
2. **Raw keyboard connection (TYPE_NULL)**: what many game and terminal views ask for; keyboards
   are expected to send key events rather than text.
3. **Text keyboard connection**: like a text field. Shows whether chords arrive as typed text.

A suggested routine for each test, first with the HIMS screen reader and then with Backtalk:

- Space with dot 1, 4, 3 and 6 on their own (the usual notetaker arrows)
- Space, Enter, and Backspace (dot 7)
- Space with dots 1-2 (often Back) and any chord HIMS uses for Escape or Tab
- A few letters and some 8-dot chords
- The function keys and scroll keys

Note what you press, in order. A press that doesn't show up in the log was kept by the screen
reader, the keyboard or the system. The log's header says which accessibility services can
intercept key presses and which keyboard is in use.

## What it never does

The key tests swallow every key while they run, so no press does anything. The probe doesn't start services, call any method on a HIMS interface, open device nodes, change settings
or use the network (it has no internet permission). Asking a connected service for its interface
name is the furthest it goes.

## Signing

`probe-debug.keystore` (password `android`) is a public key used only so every build has the same
signature and installs as an update. It protects nothing; don't use it for anything else.
