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

## What it never does

It doesn't start services, call any method on a HIMS interface, open device nodes, change settings
or use the network (it has no internet permission). Asking a connected service for its interface
name is the furthest it goes.

## Signing

`probe-debug.keystore` (password `android`) is a public key used only so every build has the same
signature and installs as an update. It protects nothing; don't use it for anything else.
