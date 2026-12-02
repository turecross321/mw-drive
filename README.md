# MW Drive

A personal Android app that makes **Spotify** react to how you're actually driving, in the spirit of
the *Need for Speed: Most Wanted* (2012) soundtrack mix. It reads live data from an OBDLink MX and
reshapes Spotify's sound as you drive. An Android Auto dashboard shows what the effects are doing.

## How the effects map to driving

| Driving (OBD) | What happens to the music |
|---|---|
| Standing still | Muffled (low-pass about 900 Hz); opens up as you pull away and is fully open at 30 km/h (adjustable) |
| Full throttle | The music gets **bigger**: chest-punch bass, presence and air, a little louder, wider, and it keeps growing the longer you hold it. On top, a resonant "rev sweep" boost climbs with the revs (about 500 Hz → 5.5 kHz). Nothing is filtered away |
| Flooring it | Kick-in: a short choke, then the filter rips open. A quick stab of the pedal triggers it a few frames early. Needs the pedal near the floor; a calm pull-away never booms, and a repeat within 4 s needs real acceleration (5+ km/h per second) |
| Upshift (manual: lift and get back on within 1.2 s) | The music dips with the clutch, then slams back in. No new kick-in |
| Downshift with a rev-match blip (clutch in, or heel-toe while braking) | Not a kick-in: just a small rev "wah" that follows the blip. The shift shockwave fires when the clutch bites in the lower gear |
| Accelerating | Reverb blooms behind the music: a little from about 1.5 km/h per second, the full amount from about 8 km/h per second (0–100 in about 12 s); at full it can be as loud as the music itself. It carries through gear changes and rings out over about a second when the pull ends. Never while braking. On/off and amount on the **Effects** card |
| Hard braking | "Crash cam": heavily muffled and ducked for as long as you keep braking hard, then a short release |
| Speed | Volume by speed, which you calibrate yourself (by default louder with speed, up to +8 dB at 130 km/h), with extra bass and presence. Impact sounds rise with speed too |

### Impact sounds

Synthesized hits with a stereo reverb tail, played on top of the music (with or without Spotify, including
the test drive and demo). On/off and volume are on the **Effects** card.

| Event | Sound |
|---|---|
| Gear shift (the new gear bites) | Sub thump + bright crack + metallic ping, ~1.5 s hall tail |
| Launch (kick-in) | Instant boom + crack, an upward whoosh into the reverb |
| Hard brake | Low boom + downward sweep + gritty crunch, cold bright reverb |
| Boost reaches MAX | A soft thump, then an airy swell with a shimmer (hits at once, long tail) |

Each sound has a cooldown (shift 0.3 s, launch 1.2 s, brake 2 s, nitro 5 s), so nothing spams.
Every sound plays the moment its event is detected (nothing waits for the beat) and is loud within a few
milliseconds; the speed swoosh peaks in about 50 ms.

### Responsiveness

| Stage | Before | Now |
|---|---|---|
| Phone test drive → engine | 10 Hz (up to 100 ms) | ~30 Hz (≤ 33 ms) |
| Demo → engine | 10 Hz | ~30 Hz |
| Engine control loop | 20 Hz (≤ 50 ms) | ~60 Hz (≤ 16 ms) |
| Brake detection | per-sample derivative, needed ≥ 50 ms between samples | 150 ms slope window, any sample rate |
| Smoothing attack (filter / boost colours) | 30 / 120 ms | 20 / 50 ms |
| Spotify EQ writes | every 50 ms | every ~24 ms, only bands that moved > 0.3 dB |
| Impact sound start | — | a few ms (pre-loaded low-latency tracks) |

Rough end-to-end from pedal to sound: about 60–120 ms on the phone speaker in the test drive (was about
200–300 ms). With real OBD, add the adapter's poll time (multi-PID fast mode, typically 50–120 ms per
update). Bluetooth audio to the car adds another ~150–250 ms that no app can remove; the kick-in reacts
to a fast pedal stab to win some of that back.

Every effect can be switched off and tuned on the **Effects** card.

**Volume:** the Effects card has an overall **Music level** (−12 to +6 dB). The **Volume by speed** card sets
how much louder or quieter the music is at each speed: a level for 0, 30, 50, 70, 90, 110, 130 and 160 km/h
(−12 to +15 dB each), with straight lines in between, shown as a graph. Calibrate it with the sliders, or at
your current speed: while driving (with real or demo data) the card shows the speed and the level there, with
**Louder here** / **Quieter here** buttons (1 dB). They change the volume at exactly that speed by bending the
two points around it. The test drive screen has the same buttons, and so does Android Auto (the **Volume** button on the dashboard). **Reset to default** brings back the old
curve. The previous "louder at 130 km/h" setting carries over as the starting curve. Everything is saved, along
with the impact sound volume. Spotify's limiter keeps the extra level from clipping.

**Stop:** the **Stop** button (in the phone app, on the notification, and on the Android Auto dashboard) stops
everything: the effects, the OBD connection, the demo and the visualizer. Android Auto doesn't let an app close
its own screen (it just relaunches it), so the car goes back to MW Drive's stopped home screen. Nothing keeps
running in the background.

## Setup

1. **Install** both Spotify and MW Drive (`./gradlew assembleDebug`, then
   `adb install -r app/build/outputs/apk/debug/app-debug.apk`).
2. Open MW Drive. The **Spotify setup** card lists what's missing:
   - **Track info access:** tap *Open settings* and turn on MW Drive under notification access.
     This gives MW Drive Spotify's track info and play/skip controls. If Android blocks it as a
     restricted setting (sideloaded apps), go to App info → ⋮ → *Allow restricted settings* first.
   - **Effect access:** one-time, from a PC with the phone connected over adb:
     `adb shell pm grant ture.mwdrive android.permission.DUMP`
     MW Drive uses it to find Spotify's audio session (Spotify announces it only to the system
     equalizer). Revoke with `adb shell pm revoke ture.mwdrive android.permission.DUMP`. An uninstall
     removes the grant; `install -r` keeps it.
   - **Visualizer audio (optional):** the microphone permission. It only lets the Android Auto spectrum
     see Spotify's output; nothing is recorded.
3. **OBDLink MX:** pair it in Android Bluetooth settings (PIN usually 1234 or 0000), close the
   official OBDLink app (only one app can connect at a time), then tap the adapter on the **Car** card.
   It's remembered and reconnects automatically. The throttle calibrates itself: the car's resting
   valve position (often 10–18 %) counts as 0, and the first time you floor it sets 100 %. The range is
   saved per adapter, so it carries over to the next drive. It only learns while the engine runs, and
   single odd readings are ignored.
4. **Android Auto** hides sideloaded apps until you enable them: Android Auto settings → tap
   *Version* 10 times → ⋮ → *Developer settings* → *Unknown sources*. Then check *Customize
   launcher* if MW Drive doesn't appear.

Then play anything in Spotify, on the phone or in Spotify's own Android Auto app.

## Android Auto dashboard

The MW Drive icon in Android Auto opens **stopped**: a home screen with the current song and a **Play** button, and
nothing running (no OBD, effects or visualizer). **Play** starts everything and goes straight to the full-screen
dashboard. It starts MW Drive, not the music: Spotify keeps doing whatever it was doing. **Stop** (or Back) returns
to the home screen and shuts everything down. On older Android Auto versions that can't give apps a drawing
surface, Play shows an info pane instead (song, effects, car, with music Pause/Play and Stop).

The dashboard is full screen, and the whole screen is the gauge, all in the album cover's colours:
- **Engine (revs):** the border of the screen. It fills from the bottom centre up both sides and meets at the
  top at redline, where it glows. Ice blue while braking hard.
- **Gas:** a glowing liquid across the full width of the bottom, inside the border. It rises with the pedal (to
  about 90 % of the screen when floored), sloshes, and tilts in corners. Boost lights it up.
- **Speed:** the background warms toward the cover's colour and its glow widens as you go faster, and a warp
  tunnel rushes out from the cover. From about 90 km/h anime-style speed lines flash in from the edges, thicker
  toward 300 km/h; a launch fires a burst of them. All speed looks run on a 0-300 km/h scale, so 100 km/h is
  still calm and the show keeps building past motorway speeds.
- **Revving** (standing still, or revving up / blipping while driving): heat builds behind the record, pressure
  rings pulse out of it faster with the revs, and the record swells and trembles. Lifting off after a big rev
  gives a white-hot "pop" (a backfire on manual upshifts too).
- **Gearbox (manual):** clutch in = the border disengages (halves pull apart, dashed and sliding); a rev-match
  blip flares the border's heads; a downshift pulls a ring in from the edges onto the record; an upshift sends
  a shockwave out.
- The spinning record and the warp tunnel are motion-blurred, and frames follow the display at Android Auto's
  30 fps (GPU drawing, about 3-5 ms per frame).
- In the middle: the album cover with its spectrum ring and particles, and the song under it. The cover breathes
  with everything: the beat when stopped, gas and boost when driving, a punch on launches and gear changes.
  The full show (beat sync, dense particles) runs **only while stopped**. While moving it stays smooth.
- Hard braking: ice creeps in from the edges.
- The album cover spins like a record while music plays, faster the faster you drive. It stops when paused.
- **Volume** (in the controls) opens the volume-by-speed calibration beside the visualizer: the current speed and
  its level, the calibration points around it, and **Quieter** / **Louder** buttons that change the volume at that
  speed (1 dB a tap, saved, same as the phone app's card). **Reset** (tap twice: it asks "Tap again to reset")
  brings back the default curve. Back returns to full screen.
- **Controls:** Stop, Demo, music Pause/Play and Volume, plus Hide (crossed-out eye) and the style (palette) button next
  to the pan button. They fold into the round "•••" button after a few seconds, or right away with Hide. The "•••"
  button or a tap anywhere on the visualizer brings them back. In Android Auto's split screen it stays inside its
  own card.

**Styles** (Effects card → *Car screen style*; in Android Auto, the palette button, which cycles them and briefly
shows the new name; saved). The gauges (rev border, gas, speed, braking ice) are the same in every style:
- **Classic:** the spinning record with the rainbow bar ring.
- **Trap:** the same record and background, but behind it a stack of smooth colour blobs in the cover's colours
  (white innermost). Each layer shows the spectrum a moment later and a bit bigger than the one inside it, so a
  kick ripples outward through the colours. The record thumps harder with the bass when stopped, and the particles
  become white dust.
- **Orb:** the spinning record in the middle of a ring of four twisting white bands that bulge in and out past
  the circle, each with its own slice of the spectrum. Between the record and the ring is a funnel of dots in the
  cover's colour, made vivid, inside a tinted glass circle. Three dotted ribbons (highs, mids, bass) swing through
  it and spill outside the ring. Everything reacts: the bass twists the funnel and makes the halo glow, the mids
  drive the flow, and the highs make the dots bigger and brighter. Kicks punch it (fully when stopped, gently while
  moving). Speed and revs speed it up, the pedal tightens the ribbons, and revs make the dots shimmer. A launch,
  gear change, rev pop, nitro or hard brake sends a ripple through the dots and bursts the ring outward, and
  braking freezes it in ice. On a wide screen the orb sits on the right and the song name sits big on the left,
  where NCS puts its logo.

**Camera shake:** the visualizer gets knocked on a launch, hard brake, gear change or boost MAX (and keeps a
light rumble while you hold a hard brake). The HUD never shakes. While moving it stays small (about 1 % of the
screen, ≤ 1°) and is gone in under half a second. The full shake only plays when stopped. Toggle it on the **Effects** card.

While it plays, the OBD connection and the effects keep running even with the phone app closed.

## Immersion extras (each switchable in the app's Immersion card)

| Extra | What it does |
|---|---|
| Corner tilt | Lateral G (phone sensors; it learns which way is forward as you drive) tilts the music toward the outside speaker, up to the set dB, and dulls the inside one a little |
| Rev-limiter stutter | Floored with the revs pinned near your limiter (set its rpm) chops the music ~14 times a second |
| Full-throttle pressure | A multiband compressor squeezes the lows harder the longer you hold it: denser, pumping bass |
| Bumps | A sharp vertical jolt while driving gives a short muffled thud and a soft sub knock |
| Exhaust crackle | Lifting off from above ~4000 rpm gives a burst of pops (on manual upshifts too) |
| Turbo whistle | A whine that rises with pedal x revs and drops when you lift or clutch in |

**Sound style:** impact sounds come in two sets: **Sci-fi** (default: FM lasers, ring-mod power-downs,
bit-crushed plasma zaps, ping-pong echoes, a Doppler fly-by that moves left to right) and **Cinematic**
(booms, whooshes, crunch). `gradlew testDebugUnitTest` writes every sound of both sets to
`app/build/sfx-preview/` as WAV files to listen to.

## Visualizer without Android Auto

**Open visualizer** in the app (or its own **MW Drive Visualizer** icon) shows the dashboard full screen on the
device itself, at 60 fps or the screen's full rate (Android Auto streams at 30): for a phone on the dash, or an
Android head unit that runs normal apps. The screen stays on, it shows over the lock screen, and a tap shows an
Exit button.

## Spotify limitations

- **Approximation:** Spotify doesn't hand its audio to other apps, so effects go through the system
  equalizer (`DynamicsProcessing`, 24 bands) attached to Spotify's audio session, the way apps like
  Wavelet work. Filter slopes and resonance are approximated, and fast sweeps can sound slightly stepped.
- **No stereo width or saturation** on Spotify. A pre-EQ can't do them. Reverb works: Android's own reverb effect is
  attached to Spotify's audio session alongside the equalizer (if a phone refuses it, the music just stays dry).
- **Impact sounds** play as separate sounds on top of Spotify (they can't be mixed into its stream).
- **Another equalizer app** attached to Spotify at higher priority takes over the session. MW Drive
  reports it in the setup card's status line and retries.
- Spotify switches audio sessions between tracks; MW Drive re-checks every 3 s and re-attaches.

## Demo drive (parked)

Switch on **Demo drive** in the phone app's Test drive card. A scripted drive (about 45 s, looping)
then feeds the effects and the Android Auto dashboard exactly like OBD data would: about 9 s stopped
(full visualizer), a full-throttle launch with manual lift-shifts to about 120 km/h, cruising, a hard
brake held down to 40 km/h, a short re-acceleration, a gentle stop. Play something in Spotify to hear
it. The phone test drive overrides the demo while it's open, and the demo switches itself off as soon
as the OBD adapter reports the car moving (over 5 km/h).

## Test drive (no car needed)

The phone app's **Test drive** screen has clutch, brake and gas pedals (press lower = harder), paddle shifters
(auto or manual), a rev counter and a speedometer. It drives a simulated **Peugeot 206 2.0 S16 / GTi** (EW10J4:
136 hp at 6000 rpm, 190 Nm at 4100 rpm, ~1050 kg, 5-speed; 0-100 in about 8.9 s, about 214 km/h flat out; the
individual gear ratios are estimates, they aren't published) that feeds the effects
exactly like the OBD adapter would. Good for tuning at a desk with Spotify playing. To try a rev-matched
downshift: hold CLUTCH, blip the gas, tap −, let go of the clutch (with the clutch down the gear changes instantly).

## Code map

- `DriveEngine.kt`: OBD + `DriveBrain` + 20 Hz control loop, shared by everything that needs it
- `audio/DriveBrain.kt`: driving data → mix state (filter, gain, boost, kick-in, shift, brake) + event counters
- `audio/SfxSynth.kt`, `audio/SfxPlayer.kt`: synthesized impact sounds and their low-latency playback
- `audio/Biquad.kt`, `audio/FxTelemetry.kt`, `audio/Spectrum.kt`: filter maths, live values and spectrum for visualizers
- `spotify/`: session discovery, `DynamicsProcessing` effect, foreground service, notification-listener bridge (track info, album art)
- `obd/ObdClient.kt`: Bluetooth SPP + ELM327/STN commands (multi-PID fast mode)
- `car/`: Android Auto dashboard (templated car app + surface renderer; drawn on the GPU once `SurfaceProbe` has
  checked that the car surface is safe, otherwise on the CPU)
- `ui/`: phone app, test drive and simulated car

## Releasing to Google Play (internal testing)

`python scripts/release.py --notes "What changed"` bumps `versionCode` (+1) and the last number of
`versionName` in `app/build.gradle.kts`, builds a signed bundle (`:app:bundleRelease`) and publishes it
to the **internal** test track.

One-time setup:
1. `pip install -r scripts/requirements.txt`
2. Signing: `keystore.properties` (see `keystore.properties.example`) in the project root or, shared by all
   apps, in `~/.android/`; or set `MWDRIVE_STORE_FILE`, `MWDRIVE_STORE_PASSWORD`, `MWDRIVE_KEY_ALIAS`,
   `MWDRIVE_KEY_PASSWORD`.
3. Play API: a service-account JSON key (Google Play Android Developer API enabled in its Cloud project) as
   `play-service-account.json` in the project root or `~/.android/`, or its path in
   `PLAY_SERVICE_ACCOUNT_JSON`. The service account needs "Release apps to testing tracks" for the app in
   Play Console → Users and permissions.

Options: `--version-name 1.0`, `--no-bump`, `--no-upload` (build only), `--draft` (required while the
app itself is still a draft in Play Console).
