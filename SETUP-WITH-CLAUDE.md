# Set this up with Claude

**For the person:** you do not need to understand this file. Open [Claude Code](https://claude.com/claude-code)
on a Mac, in a copy of this repository, and say:

> Read SETUP-WITH-CLAUDE.md and set up my Echo Show with it.

Claude does the computer work and tells you when it needs your hands: plugging in a cable, holding buttons
on the Echo, tapping in the Muse app on your phone. Expect it to take an evening.

Everything below is written for Claude.

---

## Your job

Take the person from "I have an Echo Show 5 and a Mac" to "I say *Hey Muse* and it answers". They may not be
technical. Do the work yourself, explain each step in one or two plain sentences before you do it, and ask
for their hands only when a step needs them.

Work through the phases in order. Each phase starts with a check: if the check already passes, skip the
phase. Do not skip a check.

## Rules that override everything else here

1. **Phase 3 can destroy the Echo for good.** Before it, tell the person so in plain words and get a clear
   yes. If any stop condition in that phase is met, stop; do not look for a way around it.
2. **Never write to the bootloader, preloader, LK or TrustZone partitions**, and never run a flashing
   command that this file or the unlock package's own script does not give you.
3. **The SDK token is a secret.** Never print it, never put it in a command line that is echoed, never
   commit it, never send it anywhere but the Echo. It lives in `secrets/sdk_token`.
4. **Ask before you install software on the Mac**, and say what and why.
5. **Report what happened, not what should have happened.** If a step failed or you skipped it, say so.
6. This was done once, on one Echo, from one Mac. Where what you see differs from this file, trust what you
   see, stop, and tell the person what differs.

## Phase 0: ask first

Ask the person, in one message:

- Which Echo is it? It must be an **Echo Show 5, 2nd generation (2021)**. The model number on the underside
  is **C76N8S**. Any other model: stop, this project does not support it.
- Is it still running Amazon's software (Alexa), or has it already been re-flashed with LineageOS?
- Do they have the **Muse app** on their phone, signed in?
- Do they understand that the Echo will stop being an Alexa device, and that there is no easy way back?
- Do they have a USB cable that fits the Echo's micro-USB port and carries data?

## Phase 1: tools on the Mac

Check: `adb version`, `fastboot --version`, a JDK 21 (`/usr/libexec/java_home -v 21`), and an Android SDK
with one `build-tools` and one `platforms/android-*` folder (default place: `~/Library/Android/sdk`).

Missing pieces: Android Studio's installer brings the SDK, build-tools, a platform and platform-tools
(`adb`, `fastboot`). A JDK 21 comes from any vendor's installer. `./build.sh` finds them by itself; it reads
`ANDROID_HOME` and `JAVA_HOME_21` if they are somewhere unusual.

Done when `./build.sh` ends with `DONE -> .../build/muse-native.apk`. (It creates `debug.keystore` the first
time. Tell the person to keep that file: without it the app cannot be updated without losing the pairing.)

## Phase 2: what state is the Echo in?

Connect the Echo by USB and run `adb devices -l`.

- A device with `device:cronos` whose `adb shell getprop ro.build.version.release` is `11`: it already runs
  LineageOS. Go to phase 4.
- Nothing listed, and the Echo shows Alexa: it is stock. Go to phase 3.
- Nothing listed, and the Echo shows a LineageOS setup wizard or home screen: USB debugging is off. Go to
  phase 4.

## Phase 3: unlock and re-flash (the dangerous part)

Read this whole phase before starting. Then have the person read the current first post of the `cronos`
unlock thread on XDA Forums ("amonet" by Rortiz2) with you: it is the authority, this is a summary of one
successful run.

**Stop conditions. Any one of them: stop and explain.**

- The model is not C76N8S / codename `cronos`.
- In fastboot, `fastboot getvar all` shows a product other than `CRONOS`.
- The bootloader build (`lk_build_desc`) is dated **2026 or later**. That firmware is patched; the unlock
  script's own `check_patched` refuses it. Do not bypass.
- The unlock package's script reports anything other than what the thread says to expect.
- The person hesitates.

Most of these Echos have no recovery mode that survives a bad flash. A mistake here is permanent.

**What you need** (the person fetches the first; it needs their free XDA account):

1. The `amonet-cronos` package attached to the XDA thread. Do not use copies from anywhere else.
2. The LineageOS 18.1 `cronos` build from the `amazon-oss/releases` repository on GitHub (the newest
   `lineage-18.1-*-UNOFFICIAL-cronos.zip`). Put each download in its own empty folder.

**Button combinations** (the person holds them while plugging in power):

| Hold | Boots into |
|---|---|
| All three top buttons | Amazon's fastboot |
| Mute | The unlocked ("hacked") fastboot, after the unlock |
| Volume up | TWRP recovery, after the unlock |

**Unlock.** The package's `fastbrick.sh` is written for Linux and ships a Linux `fastboot`. On a Mac, read the
script, then do what it does with the Mac's own `fastboot`: after its checks pass, the exploit is one
command, `fastboot flash brick bin/fastbrick.img`, and on a Mac it needs `-S 128M` because the image is
slightly over fastboot's default limit. The command is expected to hang and time out: that is success, and
the Echo restarts into TWRP. Run the package's checks first, by hand if you must; never skip them.

**Back up before anything else.** In TWRP, run the package's backup script (`backup.sh`). It is the only way
back to Amazon's software. Copy the backup off the Echo and tell the person where it is.

**Flash LineageOS** from TWRP over adb:

1. Format data, then wipe system, cache and dalvik.
2. `adb shell twrp sideload`, then `adb sideload <the LineageOS zip>`. Expect "script succeeded".
3. Format data again, then reboot to system.

The first start takes several minutes and ends at the LineageOS setup wizard. The person completes it on the
Echo's screen and joins their Wi-Fi.

Known facts about this LineageOS build, to tell the person: Android 11, 32-bit only, the battery always
reads 100 %, and the top **mute button acts as the power button** until this app is installed.

## Phase 4: reach the Echo with adb

On the Echo: Settings → About → tap *Build number* seven times → back → System → Developer options → turn on
*USB debugging* (and *Rooted debugging*). The person does this; guide them tap by tap.

Check: `adb devices -l` lists it as `device`, and `adb root` works.

Optional, so the cable can go: `adb shell setprop persist.adb.tcp.port 5555`, restart the Echo, find its
address (`adb shell ip -4 addr show wlan0`), then `adb connect <address>:5555`. Large installs sometimes
stall over Wi-Fi; retry, or use the cable.

In zsh, do not keep `adb -s <serial>` in a variable: it is passed as one word. Use a shell function.

## Phase 5: the SDK token

The person signs in at <https://gadgets.muse.ai/settings/sdk-tokens>, creates a token and pastes it to you.
It starts with `mgst_`.

Write it to `secrets/sdk_token` (one line), `chmod 600` it, and check `git status` shows nothing under
`secrets/`. Do not repeat the token back.

## Phase 6: build and install

```sh
./build.sh
./install.sh <serial>        # installs, grants permissions, hands over the token
./setup-echo.sh <serial>     # screen always on, Wi-Fi power saving off, speaker level, Bluetooth on
```

Check: `adb shell pidof com.musenative.app` prints a number, and
`adb logcat -d | grep MuseNative` shows `3D world built`.

When the Echo asks which app to use as Home, the person picks **Muse** and *Always*.

## Phase 7: pairing

The Echo's screen says what it is waiting for. The person opens the Muse app on their phone, adds a gadget
and confirms. Bluetooth must be on, on both.

Check: `adb logcat -d | grep MuseNative` shows `registered with the Muse`, and a line `link up in ... ms`.

If the screen says "No valid SDK token on this device", phase 5 or the token push in `install.sh` did not
work: check that `secrets/sdk_token` exists and starts with `mgst_`, then run `./install.sh` again.

## Phase 8: prove it works

Do each of these and read the log (`adb logcat -d | grep -E "MuseNative|MuseWake"`); do not take the screen's
word for it.

| Do | Expect in the log |
|---|---|
| The person says "Hey Muse" | `heard HEY_MUSE`, then `LIVE after ... ms` |
| They ask a question | `first reply audio`, `muse said ... chars` |
| Everyone stays quiet for 10 s | `call finished: idle_timeout` |
| They rub a side of the Echo | `petting heard` |

`adb shell input keyevent 25` (volume down) starts and ends a call if the wake word is the thing in doubt.

**Do not test a call by playing speech from the Mac's speaker.** Muse hears herself over it and answers her
own voice in a loop.

## Phase 9: hand over

Tell the person, briefly:

- What the buttons do (README, "Buttons").
- After the Echo restarts, the speaker level and Wi-Fi setting reset: run `./setup-echo.sh` again.
- Where the backup from phase 3 is, and to keep `debug.keystore` and `secrets/` safe and private.
- What you could not get working, if anything.

## When something goes wrong

| What you see | Likely cause | What to do |
|---|---|---|
| `adb` says "No route to host" but the Echo answers ping | The Mac's adb server is stale | `adb kill-server`, then connect again |
| Calls take 10 s or more to start | Wi-Fi power saving is on again | `adb shell iw dev wlan0 get power_save`; `./setup-echo.sh` |
| Muse listens but never answers, ping to the router is 100 ms or more | The Echo's Wi-Fi radio came out of a hop between access points in a slow state | The app re-joins Wi-Fi by itself within about a minute (`wifi slow … joining again` in logcat, history in the app's `files/wifi-heal.log`). To test it: `adb shell am start -n com.musenative.app/.MainActivity --es wifiheal test` |
| "Connecting" for a long time, log shows status 502 | Muse's server is asleep | Open the Muse app on the phone, try again |
| Pairing never starts | Bluetooth is off or was removed | `./setup-echo.sh` turns it back on |
| The screen stays black in a lit room | The app may not change the brightness | `adb shell appops set com.musenative.app WRITE_SETTINGS allow` |
| Muse is too quiet or too loud | Speaker amplifier level | `adb shell tinymix 84 <0-158>` (116 is the author's choice) |
| The dogs lie down by themselves | Something near the Echo sounds like rubbing | The last 20 triggers are saved in the app's `files/pets/` folder; listen to them |

If a problem is not in this table, find its cause before you change anything, and tell the person what you
found.
