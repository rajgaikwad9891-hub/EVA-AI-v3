# EVA AI — Phase 1: UI analysis & architecture

Reference: the uploaded 3-phone screenshot (branded "Orby"; every instance is rebranded to **EVA AI**).

## 1. Visual language (from the reference)
| Token | Value used |
|---|---|
| Background | near-black `#07030F`, deep plum gradients `#2A0F4A → #14072A → #07030F` |
| Accent | neon purple `#9D4EFF`, magenta/pink `#E040FB`, indigo `#4F46E5` |
| Surfaces | glassmorphism: white @ 8–14 % fill + 1 dp white @ 20 % border, 18–26 dp radius |
| Type | Serif (headlines/body, as in the reference); white 100 % / 70 % / 50 % |
| CTA | horizontal purple→lilac→purple gradient pill, 52 dp tall; secondary = dark `#2B2238` pill |
| Motion | swirling orb, waveform bars, pulsing mic ring, breathing glow |

## 2. Screens
**A. Onboarding (phone 1).** Glowing blue→magenta ring orb with white mic · pill "Smart Voice Assistant" · serif headline "Seamless Control, Powered by EVA" · subtitle · 3 pager dots (swipeable) · gradient **Create account** · dark **Log in**. (EVA has no cloud accounts: both open a *local* profile screen; nothing is uploaded.)

**B. Home (phone 2).** Avatar + "Good Day / name" + bell (→ Reminders) + gear (→ Settings, added) · two glass cards *Chat With EVA AI* / *Speak with EVA AI* · Categories (Market, Wellness, Coding, Business; **Browse All** opens 12 categories) · quick chips Notes/Reminders/History (added) · Recent Activity list (mic/chat icon, title, dd.MM.yyyy) with **See All**. Offline banner when disconnected.

**C. Voice (phone 3).** Gear (top-left) · status pill (replaces "Get Plus": shows model or *Offline*) · new-chat button (top-right) · animated swirl orb with live waveform (reacts to mic level; faster spin while thinking; bars pulse while speaking) · two-tone prompt text (white = EVA/you, purple = live transcript) · bottom row: chat (text mode) · big mic with pulsing dotted ring · close ✕.

**D. Additional (same style):** AI Chat · Settings · API Configuration · Language · Chat History (search/delete) · Notes & To-do · Reminders · About.

## 3. Architecture (MVVM + repository-style stores, manual DI)
```
ui/ (Compose screens, theme, components)  ──▶  vm/AssistantViewModel (StateFlow)
                                                  │
        ┌──────────────┬──────────────┬───────────┼───────────────┬────────────────┐
   net/GeminiClient  net/LiveData   data/EvaDb   data/Settings   data/SecureKeyStore  voice/ + service/
   (SSE streaming)   (Open-Meteo,   (Room:       Store          (Android Keystore    SttEngine, TtsEngine,
                     Frankfurter,   sessions,    (DataStore)    AES-GCM)             WakeWordService (FG svc),
                     Google News)   messages,                                        EvaNotificationListener
                                    notes, reminders)         device/DeviceActions, LocalCommands, ReminderWorker (WorkManager)
```
**Flow of one turn:** speech/text → `AssistantViewModel.handle` → (offline or no key → `LocalCommands`) else Gemini stream → reply text with `[[LANG:xx]]` (language for TTS) and optional `[[ACTION:{…}]]` → sensitive actions (call, SMS, share, calendar, alarm) show a confirm dialog → `DeviceActions` runs real Android intents / API calls and reports only what the system actually did.

**Automatic language:** no selector is required. Gemini is instructed to answer in the language/script of the latest message (incl. Hinglish) and to tag it; the tag picks the TTS voice. Optional "recognition hint" in Language settings only helps the phone's speech recognizer.

**Backend-proxy readiness:** all Gemini traffic goes through `GeminiClient`; changing `base` URL + auth header (and dropping the on-device key) is the only change needed to route via a server.
