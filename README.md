# EVA AI — Personal AI Voice Assistant (Android)

Kotlin · Jetpack Compose · MVVM · Room · DataStore · Android Keystore · WorkManager · Google Gemini.

> **Status: source complete, NOT yet compiled or run.** The environment this was written in could not reach the Android SDK / Maven (network blocked), so no build, lint, emulator or device test was performed. Expect to fix a few compile errors on first build (see "First build"). Nothing below claims verification that did not happen.

## Requirements
Android Studio Ladybug+ (or JDK 17 + Android SDK 35 + Gradle 8.9), a phone with Android 8.0+ (API 26+), a Gemini API key from https://aistudio.google.com/apikey.

## Setup
1. Open this folder in Android Studio → let Gradle sync (it creates `local.properties` with `sdk.dir`).
2. **API key — pick one:**
   - *In the app (recommended):* Settings → API Configuration → paste key → Save → Test connection. It is encrypted with an Android Keystore key and persists across launches.
   - *Personal prototype shortcut (optional):* create `local.properties` yourself with `GEMINI_API_KEY=...` (git-ignored; this archive ships **without** it). On first launch it is copied into the encrypted store. ⚠ An APK built this way contains the key and can be unpacked — never share that APK. The key was pasted in a chat, so **rotate it** in Google AI Studio when you can.
3. Run on a device (microphone features need real hardware).

## Build
- Debug APK: `./gradlew :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`
- No SDK locally? Push to GitHub and run the **Build EVA AI APK** workflow (`.github/workflows/build.yml`); download the artifact. (Add a repo secret `GEMINI_API_KEY` only if you want the seed, and keep that APK private.)
- Release: create a keystore (`keytool -genkeypair -v -keystore eva.jks -alias eva -keyalg RSA -keysize 2048 -validity 10000`), add `RELEASE_STORE_FILE / RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD` to `local.properties` or env vars, then `./gradlew :app:assembleRelease`. (Gradle wrapper files are not included; Android Studio generates them, or run `gradle wrapper --gradle-version 8.9`.)

## First build — likely friction points
Compose/Material icon names, AGP/Kotlin/KSP version pairing and API-level extras (`EXTRA_ENABLE_LANGUAGE_DETECTION`) were written from memory and are the most likely compile errors. Gradle will name the file and line; each is a one-line fix.

## Testing checklist (all still to do on a device)
- [ ] Builds; app launches; onboarding → profile → home
- [ ] API: save key, Test connection = Connected; wrong key shows a clear error; Remove key works
- [ ] Chat streams a reply; context kept across turns; image attach + question
- [ ] Voice: mic permission prompt; speak Hindi / Marathi / Gujarati / English / Russian / Spanish → reply language matches; TTS voice present (else a warning appears)
- [ ] Interrupt EVA while speaking by tapping the mic
- [ ] "Hey EVA" toggle (Settings) → notification appears → say it with app open and with screen off
- [ ] Actions: open app, settings page, alarm, reminder, calendar, call (confirm), SMS (confirm), map, navigate, share, battery, network, notifications (after granting access)
- [ ] Weather / currency / news return labelled "📡 Live data"
- [ ] Airplane mode: offline banner, notes/reminders/history work, "battery", "open <app>", "remind me in 5 minutes to …" work, chat explains it needs internet; reconnect clears the banner
- [ ] Notes/To-do CRUD, reminders fire, history search/delete/delete-all, rotation, small and large screens

## Known limitations (honest)
- **Speech language errors (12/13):** offline mode is only requested when the on-device pack is installed (checked on Android 13+); otherwise recognition falls back to online/default, then mr-IN/gu-IN → hi-IN → en-IN. The wake-word service backs off 10–30 s instead of retrying rapidly.
- **Wake word** is a speech-recognizer loop, not a low-power keyword engine: higher battery use, may beep on some phones, and Android only allows starting the microphone service while the app is visible. With the app in the background/screen off it posts a notification (full-screen intent where permitted) rather than forcing the app open. For production use a dedicated engine (e.g. Picovoice Porcupine, needs its own access key).
- **Automatic speech language:** Android's `SpeechRecognizer` normally recognizes one language at a time (device default). Android 13+ language detection is requested but only honoured by some recognizers. If Marathi/Gujarati aren't recognized, install those Google speech/offline language packs or set a hint in Settings → Language. Reply language (Gemini) and TTS voice follow the detected language automatically; a missing TTS voice triggers a warning.
- **Offline:** Gemini needs internet. Offline you get local commands, notes, reminders, history and device info only; offline speech needs downloaded language packs.
- **Device actions** hand off to system apps (Clock, Calendar, Messages, Dialer). EVA reports "opened/sent to…", never "done", because Android doesn't tell it whether you pressed Save/Send. Direct calling needs the Phone permission, otherwise the dialer opens.
- **Reminders** use WorkManager (approximate timing under Doze/battery saver). They are not guaranteed exact.
- **Accounts:** none. "Create account/Log in" make a local profile.
- **Live web grounding** (Google Search through Gemini) is optional and may require a billing-enabled key.
- Currency uses ECB reference rates (not every currency). News uses Google News RSS headlines only.
- On-device key storage is suitable for a personal prototype; a published app should use a backend proxy.

## v3.5 — Part 1

- **Default model** is now `gemini-4-hydrogen`; Settings → API Configuration offers `gemini-4-hydrogen`, `gemini-3.5-flash-lite` and `gemini-4-neon` as one-tap chips (the field stays editable). A model name you already saved keeps working.
- **Speech error 11 (`ERROR_SERVER_DISCONNECTED`)**: the dead recognizer is destroyed and recreated with backoff (voice screen: up to 3 silent retries; wake-word service: 0.4 s → 5 s). New `voice/MicArbiter.kt` is a shared mutex with a 250 ms teardown gap, so the wake-word service and the voice screen never hold the microphone at once.
- **Incoming calls**: "answer the call" / "reject the call" use `TelecomManager` (`ANSWER_PHONE_CALLS`, `READ_PHONE_STATE`, requested on demand). Rejecting needs Android 9+; otherwise, or if the phone refuses, EVA taps Answer/Decline through the accessibility service when it is enabled.
- **Web**: "search on google …", "open youtube …", "open website …" (only http/https links are opened).
- **Phone control (optional)**: enable *EVA AI* in Settings → Accessibility. Commands: scroll up/down, back, home, recents, tap "<label>", read screen, WhatsApp send. It pauses automatically on payment / UPI / bank / PIN screens (Back/Home/Recents still work) and never types or taps pay buttons. WhatsApp sends always ask for confirmation first.

## v3.5 — Part 2

- **Languages:** Settings → Language now offers Auto-Detect, English, Hindi, Marathi, Punjabi, Gujarati, Russian and Spanish. Punjabi is in speech-detection and the fallback chain. Gemini is told to always reply in the exact language and script you used and to set the matching `[[LANG:xx-XX]]` tag.
- **Offline commands:** time/date (en, hi, mr, pa, ru, es), simple arithmetic (`25 * 4`, `150 + 45`), alarms (English and Hindi, e.g. `अलार्म लगाओ सुबह 6 बजे`), `याद रखना …` notes, and `मौसम` (weather itself still needs internet).
- **Alarms** are set silently (`EXTRA_SKIP_UI`), with a fallback that opens the Clock app; the `SET_ALARM` permission was added.
- **Quiet no-speech:** speech errors 6/7 no longer show an error notice.
- **Pay Guard** ignores EVA's own screens and Termux.
- **Build:** Android Gradle Plugin is now 8.5.2 (Gradle 8.7 compatible); compileSdk stays 35.

## v3.5 — Part 3

- **Local LLM (Ollama / llama.cpp):** new `net/LocalLlmClient.kt`. Settings → API Configuration → *Local LLM* has an on/off switch, endpoint (default `http://127.0.0.1:11434`), model name and a *Test* button. It tries Ollama's `/api/chat` first and falls back to the OpenAI-compatible `/v1/chat/completions` that llama.cpp's `llama-server` offers (usually `http://127.0.0.1:8080`). It is used when the switch is on **or** when no Gemini key is saved. The same system prompt applies, so the strict same-language rule and the first-line `[[LANG:xx-XX]]` tag are unchanged (plus a short reminder for small models, and a script-based fallback for the TTS language if a small model forgets the tag). `<think>…</think>` blocks from reasoning models are hidden. `res/xml/network_security_config.xml` allows plain `http://` only for `127.0.0.1`, `localhost` and `10.0.2.2`; a LAN IP would additionally need to be added there.
- **2-step offline chaining:** `"open whatsapp and then scroll down"`, `"battery batao uske baad network"`, `"बैटरी फिर नेटवर्क"`. Separators: `and`, `then`, `and then`, `uske baad`, `फिर`, `उसके बाद`. A chain runs only when *both* halves are understood by the offline parser; step 2 is skipped if step 1 fails; steps that need confirmation (call, SMS, alarm, WhatsApp send, share, event) are never chained; `"open youtube and search lofi"` stays one YouTube search. Chaining runs on the offline / no-key path.
- **Car mode:** say `"car mode on"` / `"car mode off"` (also `कार मोड चालू/बंद`, `car mode chalu/band karo`). While on: replies are asked to be ≤ 2 short sentences, spoken text is trimmed to two sentences without links or markdown, replies are spoken even if "Speak replies" is off, and the mic re-opens after every spoken reply (up to 6 silent retries). State is in memory only and resets when the app process ends.
- **Floating EVA orb:** `service/EvaFloatingOverlayService.kt` + `SYSTEM_ALERT_WINDOW`. Settings → *Floating EVA orb* asks for "Display over other apps", then shows a draggable glowing orb (Ready / Listening / Thinking / Speaking / Pay Guard). Tap opens the Voice screen; drag moves it and it snaps to a screen edge. It hides while EVA is on screen. **Pay Guard** appears while `EvaAccessibilityService.isPaused` is true and returns to Ready (or the live voice state) when it clears. It runs as a small foreground service (`specialUse`) with a "Hide" button in its notification. Pay Guard now judges the window actually in front instead of the package that raised the event, so another window of EVA's own can't clear a pause.

Not yet compiled or run on a device (see the status note at the top). New things to check: orb appears after granting the permission; Pay Guard turns red on a UPI screen and clears after leaving it; tap opens Voice with the mic listening; Local LLM *Test* against Ollama and against `llama-server`.

## v3.5 — Part 5

- **Swipe:** `swipe left` / `swipe right` / `baaye swipe` / `daaye swipe` / `बाएं स्वाइप` / `दाएं स्वाइप`. The direction is the way the finger moves. Uses `dispatchGesture()`, so the accessibility config now sets `canPerformGestures` (turn EVA's accessibility access off and on after updating if swipes don't run).
- **Type / quick reply:** `type …`, `reply …`, `reply karo …` fill the focused (or only) text box, replacing what was there. Nothing is sent until you say `press send`. Blocked on Pay Guard screens and password fields.
- **Silence a ringing call:** `silent call`, `mute call`, `phone silent`, `कॉल साइलेंट करो`, `फोन साइलेंट करो`. `silenceRinger()` only works for the default Phone app, so EVA normally switches the ringer to vibrate (silent if Do Not Disturb access is granted) and restores it when ringing stops. If the app process is killed before then, restore the ringer by hand.
- For swipe, type and `press send`, EVA first moves its own screen to the back so the action reaches the app underneath.

To check on a device: swipe in a gallery; type then press send in a WhatsApp chat opened before tapping the orb; type on a bank screen (must refuse); silent call with and without Do Not Disturb access, then confirm the ringer comes back.

## v3.5 — Part 6

- `scroll`, `read screen` and every `tap "<label>"` now also move EVA to the back first, so they act on the app underneath. Voice "tap …" therefore no longer presses EVA's own buttons.
- `scroll` and `read screen` re-check Pay Guard on the window in front before acting.
- With Gemini / Local LLM, a spoken request now hears the screen text and any phone-control failure; the mic is closed while EVA speaks them.

To check on a device: open WhatsApp, tap the orb, then try scroll down, read screen and tap; repeat read screen over a bank/UPI screen (must refuse).
