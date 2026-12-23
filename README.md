# muse-for-echoshow

Turns a re-flashed **Amazon Echo Show 5 (2nd generation)** into a Muse gadget: say "Hey Muse", talk, and
watch a small 3D world while it waits.

This is an unofficial hobby project. It is not affiliated with or supported by Meta or Amazon.

![Muse on the swing with her dogs, then the camera turns to the Mackinac Bridge and its road sign](docs/media/demo.gif)

| | | |
|---|---|---|
| ![Brooklyn Bridge behind the square, with its name on a road sign](docs/media/brooklyn-bridge.png) | ![Lumbini behind the square](docs/media/lumbini.png) | ![The square at night](docs/media/night.png) |
| ![Muse and the dogs walking along the street at Christmas](docs/media/street.png) | ![The apartment: hallway with stairs, and the living room](docs/media/apartment.png) | ![Muse in the kitchen](docs/media/kitchen.png) |

Screen recordings from the Echo itself (960 × 480).

## Not technical? Let Claude do it

Open [Claude Code](https://claude.com/claude-code) on a Mac in a copy of this repository and say:

> Read SETUP-WITH-CLAUDE.md and set up my Echo Show with it.

[SETUP-WITH-CLAUDE.md](SETUP-WITH-CLAUDE.md) walks Claude through everything, including the risky unlock step, and tells it
when to stop and ask you. You still need the Echo, a USB cable, the Muse app on your phone and an evening.

## What it does

- **Voice calls with Muse.** "Hey Muse", a tap on the screen or the volume-down button starts a call;
  ten quiet seconds end it.
- **A living home screen.** Muse walks between a park, a street and her apartment, with two dogs. Weather,
  time of day and festivals (US and Nepal) change the scene. A monument from the US or Nepal stands behind
  the square, with its name on a road sign.
- **Petting.** Rub the sides of the Echo or tap its top and the dogs roll over.
- **Dark room.** The screen goes black when the room is dark and comes back with the light.

## What you need

| | |
|---|---|
| Device | Echo Show 5, 2nd generation (2021, codename `cronos`), already running **LineageOS 18.1** with USB or Wi-Fi debugging on |
| Phone | The Muse app, signed in, to pair the gadget over Bluetooth |
| SDK token | Your own, from <https://gadgets.muse.ai/settings/sdk-tokens> |
| Computer | A Mac with the Android SDK (build-tools and one platform) and JDK 21 |

**Unlocking and re-flashing the Echo is not covered here and can permanently brick it.** Follow the
`cronos` unlock thread on XDA Forums and the LineageOS `cronos` release notes, and read their warnings
first. Only some firmware versions can be unlocked.

The app is 32-bit ARM only and has been run on exactly one device: the author's. The build has only been
run on macOS.

## Install

```sh
git clone https://github.com/maharjannickesh/muse-for-echoshow
cd muse-for-echoshow

# 1. your SDK token: one line, starts with mgst_
mkdir -p secrets && echo 'mgst_your_token_here' > secrets/sdk_token

# 2. build (creates its own signing key the first time)
./build.sh

# 3. install on the Echo (give the adb serial if more than one device is connected)
./install.sh 192.168.1.50:5555

# 4. optional device tweaks (screen always on, Wi-Fi power saving off, speaker level)
./setup-echo.sh 192.168.1.50:5555
```

Then pair: the Echo's screen shows what to do; open the Muse app on your phone and add the gadget.
The pairing is stored on the Echo only.

`secrets/` and `*.keystore` are ignored by git. Keep the signing key (`debug.keystore`): an app signed
with a different key cannot update the installed one, and reinstalling wipes the pairing.

`install.sh` and `setup-echo.sh` were written from the steps used on the author's device; they have not
yet been run from scratch on a second one.

## Buttons

| | |
|---|---|
| Top button | Hardware microphone switch |
| Volume down | Start or end a call |
| Volume up | Cut Muse off while she is talking |
| ☰ (top left) | Pick the sky, a festival, a place or a tour |

## Tests

The protocol code is plain Java and is tested on the desktop against vectors from Meta's SDK.

```sh
./test-noise-voice.sh                         # Noise handshake and voice call, no network
git clone https://github.com/meta/muse-gadget-sdk ../muse-gadget-sdk
./test-pairing.sh                             # pairing and token storage, needs the SDK checkout
```

## Layout

| | |
|---|---|
| `src/com/musenative/app` | The Android app: screen, 3D world, audio, wake word, petting |
| `src/com/musenative/{crypto,noise,voice,pairing,store,avatar}` | Java ports of the Muse Gadget SDK's Python reference |
| `native/`, `libs/`, `assets/kws` | Prebuilt 32-bit libraries and a keyword model (see `NOTICE`) |
| `wakeword/` | How `libmuse_wakeword.so` is built from the SDK (needs the Android NDK) |
| `test/` | Desktop tests and their vectors |

## Known problems

- If something near the Echo plays speech loudly while Muse is talking, she can hear herself and keep
  answering.
- Muse's server sleeps when idle; the first call after a long pause can take a few seconds or fail once.
- The speaker level and Wi-Fi power-save setting reset when the Echo restarts (`setup-echo.sh` again).
- The Echo's Wi-Fi radio sometimes turns slow after hopping between access points (100–300 ms to the router), and Muse then listens without answering. The app checks twice a minute and re-joins Wi-Fi when it sees this, outside calls.
- Festival dates are only filled in for 2027.

## Licence

Apache License 2.0, the same as the Muse Gadget SDK this is ported from. See `LICENSE` and `NOTICE`.
