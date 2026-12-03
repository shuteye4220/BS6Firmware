# Service interfaces (Binder / AIDL)

Method signatures recovered statically from the DEX of the extracted APKs
(androguard). Descriptors are Dalvik‑style (`I`=int, `Z`=boolean, `[B`=byte[],
`V`=void, `L…;`=object). These are the real API boundary between the HIMS apps
and the braille hardware.

## Keyboard / system service

**`com.jawon.han.input.IHanBrailleInputService`**

```
injectKey(I I I)V
set6DotMode(Z)V                     is6DotMode()Z
setAvailableSystemKey([I)V          setKey2StopTTS([I)V
lockHomeKey()V                      unlockHomeKey()V
lockSystemKey()V                    releaseSystemKey()V
playMacro(Ljava/lang/String;)V      setMacroPeriod(I)V   getMacroPeriod()I   setMacroDelayInputMode(Z)V
powerOff()V                         powerOffAppResponse()V
setAtlasFrequency(I)I
setProductionMode(I)I
updateScanChipFirmware([B)I
printEmulatorLcd(Landroid/graphics/Bitmap;)V
appLoadingComplete()V               getLoadingCompleteStatus()I
checkUpgradeStatus()Z               setUpgradeStatus(Z)V
checkTTSStopFlag()Z                 eraseTTSStopFlag()V
getJpnInputMode()I / setJpnInputMode(I)V / getJpnDialogState()I / setJpnDialogState(I)V / setJpnComposingText(String)V
registerCallback(IHanBrailleInputServiceCallback)V   unregisterCallback(…)V
```

**`com.jawon.han.input.IHanBrailleInputServiceCallback`**
```
onResponse(I I Ljava/lang/String;)Z     // key / event delivery back to the app
```

Reading: the keyboard + system keys are mediated by a **scan‑chip MCU**
(`updateScanChipFirmware`), with `injectKey` for synthetic input,
`set6DotMode` for 6‑ vs 8‑dot, and `setAtlasFrequency`/`setProductionMode`
exposing the internal **"Atlas"** controller. `printEmulatorLcd(Bitmap)` suggests
a visual LCD emulator distinct from the braille cells.

## Display service (external DotPad accessory)

**`com.selvashc.dotpad.IDotPadLineInterface`**

```
onLineData(Ljava/lang/String;)V
onLineDataWithCursor(Ljava/lang/String; I I)V
onRawLineData([B)V                  // raw dot bytes — the low-level path
onMultiLine(Ljava/lang/String;)V
onMultiLineString(Ljava/lang/String;)V
onMultiLineRaw(Ljava/lang/String;)V
onMultiLineDataAndLinePos(Ljava/lang/String; I)V
onMultiLineLinePos(I)V
onDotPatternImage(Landroid/graphics/Bitmap;)V
onIcon(Landroid/graphics/Bitmap;)V
onAllDown()V                        // clear all cells
isConnectDevice()Z
```

Also present: `IDotPadMathGraphInterface`, `IDotPadMathFormulaInterface` for
tactile math/graphics.

## Braille character model

**`com.jawon.han.haninputmethod.data.IBrailleChar`**
```
getBrailleText()String   getReadBrlText()String   getLCDText(I)String   getTTSText(I)String
getPasswordText()String  getEnglishChar()Z / setEnglishChar(Z)V
getBrailleCharAt(I)IBrailleChar   indexOf(IBrailleChar)I   include(IBrailleChar)Z   size()I
getWordId()I / setWordId(I)V
```

## Open question — reachability

Whether these services are `exported` and callable by a **non‑system** app, or
locked behind a HIMS **signature/system permission**, was not determined (the
manifest check was not completed). Expectation: they are system‑level and most
likely signature/permission‑protected, which would block a plain third‑party
bridge app. This is the key thing to verify for the chroot‑bridge path — see
[next-steps.md](next-steps.md).

---

## Transaction numbers (from the system framework, firmware R04_20230912)

The BS6 Probe app found that these interfaces live in the device's **system framework**
(`/system/framework/framework.jar`, class `classes4.dex`), not in any app, which is why an
ordinary app sees them through `ServiceManager` but can't load their classes (Android hides the
non-public parts of framework classes). The method numbers below were read from the framework's
own `$Stub$Proxy` classes, so they are exact. The probe calls the read-only getters directly from
these numbers.

The six services registered in `ServiceManager`:

| ServiceManager name | Interface |
|---|---|
| `han_brailleinput` | `com.jawon.han.input.IHanBrailleInputService` |
| `han_cellout` | `com.jawon.han.output.IHanCellOutService` |
| `han_lcdout` | `com.jawon.han.output.IHanLcdOutService` |
| `han_beep` | `com.jawon.han.output.IHanBeepService` |
| `han_devicecontrol` | `com.jawon.han.util.IHanDeviceControlService` |
| `han_network` | `com.jawon.han.util.IHanNetworkService` |

### `han_brailleinput` — IHanBrailleInputService

Read-only getters: 13 `checkTTSStopFlag()Z`, 18 `checkUpgradeStatus()Z`,
20 `getLoadingCompleteStatus()I`, 22 `is6DotMode()Z`, 25 `getJpnInputMode()I`,
27 `getJpnDialogState()I`, 28 `getMacroPeriod()I`.

State-changing / hardware (not called by the probe): 1 `injectKey(III)V`,
2 `playMacro(String)V`, 3 `registerCallback(cb)V`, 4 `unregisterCallback(cb)V`,
5 `printEmulatorLcd(Bitmap)V`, 6 `lockSystemKey()V`, 7 `releaseSystemKey()V`,
8 `lockHomeKey()V`, 9 `unlockHomeKey()V`, 10 `setAvailableSystemKey([I)V`,
11 `setKey2StopTTS([I)V`, 12 `eraseTTSStopFlag()V`, 14 `powerOff()V`,
15 `powerOffAppResponse()V`, 16 `appLoadingComplete()V`, 17 `setUpgradeStatus(Z)V`,
19 `setAtlasFrequency(I)I`, 21 `set6DotMode(Z)V`, 23 `setJpnComposingText(String)V`,
24 `setJpnInputMode(I)V`, 26 `setJpnDialogState(I)V`, 29 `setMacroPeriod(I)V`,
30 `setMacroDelayInputMode(Z)V`, 31 `updateScanChipFirmware([B)I`, 32 `setProductionMode(I)I`.

Callback **IHanBrailleInputServiceCallback**: 1 `onResponse(I I String)Z` — how key events
come back to a registered listener.

### `han_cellout` — IHanCellOutService (the built-in display)

This is the write path to the built-in 20 cells that `braille-architecture.md` left open: the
output goes here, not through the external DotPad's `IDotPadLineInterface`.

Read-only getters: 13 `getCurrentCellLine()I`, 14 `getTotalCellLine()I`.

Other: 1 `useCellOut(Z)V`, 2 `printCell(String,Z)V`, 3 `printCellCursor(String,I,I)V`,
4 `registerCallback(cb)V`, 5 `unregisterCallback(cb)V`, 6 `processScrollKey(I)Z`,
7 `printCellDirect([B)V`, 8 `setPreviewOption(String,I)V`, 9 `startCursorPos(I)Z`,
10 `startCursorRange(I,I)Z`, 11 `setCursorType(I)Z`, 12 `setCursorBlinkOn(Z)V`,
15 `setCurrentCellLine(I)Z`, 16 `setTerminalScreenReaderCell(Z)V`.
Callback **IHanCellOutServiceCallback**: 1 `onResponse([B)V`.

### `han_lcdout` — IHanLcdOutService

1 `registerCallback(cb)V`, 2 `unregisterCallback(cb)V`, 3 `print(String)V`,
4 `setPreviewOption(String,I)V`. Callback: 1 `onResponse(String)V`. No read-only getters.

### `han_beep` — IHanBeepService

1 `playBeep(I)V`, 2 `playTone()V`. No read-only getters.

### `han_devicecontrol` — IHanDeviceControlService

Read-only getters: 1 `isVoiceTriggerSupported()Z`, 3 `isVoiceTriggerEnabled()Z`,
5 `getSwLock()Z`, 11 `isSppBtEnabled()I`, 13 `getUSBLanMacAddress()String`,
14 `getUSBConnectionStatus()I`, 17 `getDeviceType()String`, 18 `getOTGConnectionStatus()I`,
19 `getSysWakeupReason()I`, 20 `getCTSVersion()I`, 21 `getSysBoardID()I`, 28 `isUsbSerEnabled()I`.

Other: 2 `enableVoiceTrigger(Z)V`, 4 `setSwLock(Z)Z`, 6 `enableUSB(Z)V`, 7 `enableSppBT()I`,
8 `disableSppBT()V`, 9 `readSppBT([B)I`, 10 `writeSppBT([B)I`, 12 `initialize_H532Bioctl()V`,
15 `shellCommand(String)I`, 16 `setLanguageProperties(I)V`, 22 `setH532BProductionMode(I)I`,
23 `setH532BKeyscanCheckMode(I)I`, 24 `enableUsbSer()I`, 25 `disableUsbSer()V`,
26 `readUsbSerial([B)I`, 27 `writeUsbSerial([B)I`.

### `han_network` — IHanNetworkService

Read-only getter: 4 `getSharedList()[String`.
Other: 1 `shareFolder(String,String)Z`, 2 `unshareFolder(String)Z`, 3 `isSharedFolder(String)Z`.
