# First-run onboarding — plan

Goal: a short, friendly setup flow on first launch that covers permissions, recording, background
reliability, providers and a starting policy. Every step can be skipped except the audio permission
step (the app is useless without it). Replaces the bare `PermissionGate` in `ui/MainActivity.kt`.

## Steps (registry: enum `SetupStep` in `ui/SetupState.kt`, UI in `SetupStep.ui()` in `ui/Onboarding.kt`)

The step order is the declaration order of `SetupStep`; each entry carries its heading, whether it can be skipped
and when it counts as done. Its icon and body live in one exhaustive `when` (`SetupStep.ui()`), so adding a step
is: one enum entry + one `when` branch (the compiler flags the missing branch) + a row in the table below.

| # | Step | Skippable | "Done" when (live, re-checked on resume) |
|---|------|-----------|-------------------------------------------|
| 1 | **Welcome** — what the app does + privacy promise: no servers, bring your own services, nothing uploaded until you set up a provider | yes (just "Start") | always |
| 2 | **Permissions** — audio files (`READ_MEDIA_AUDIO`) + notifications (`POST_NOTIFICATIONS`) + contacts (`READ_CONTACTS`, optional). Explains why; one button asks for all three. If the system won't ask again, an "Open app settings" button appears | **no** for audio (Next disabled until granted); notifications are optional | audio granted (notifications tracked separately) |
| 3 | **Call recording** — "Phone → ⋮ → Settings → Record calls → Auto record calls", button opens the dialer's call settings (`TelecomManager.ACTION_SHOW_CALL_SETTINGS`), shows "N recordings found" (DB count after a scan; Rescan button) | yes | N > 0 |
| 4 | **Background (Samsung)** — Battery → Background usage limits → Never sleeping apps; buttons open app info (Battery → Unrestricted) and the battery-optimization list | yes | `PowerManager.isIgnoringBatteryOptimizations` |
| 5 | **Transcription** — the same RunPod section as the Providers screen (shared composable `TranscriptionProviderFields`), in two steps: 1) "Open RunPod API keys" + the key field; 2) one **Set up** button that saves the key, finds the account's ivrit.ai endpoint or creates one (`RunPodSetup`, see docs/plans/provider-setup.md), saves it and checks it. Once set up the section collapses to "✓ RunPod is set up" (Check / Change key). Endpoint ID, model and worker price sit under a collapsed **Advanced** with Save / Test connection. The result is a large green / red card with a plain hint. **Next is disabled until transcription is set up** (the status line says "tap Set up below, or Skip"); Skip stays available (Dec 2026: users pressed Next after pasting a key and didn't understand why nothing worked) | yes | transcriber `isConfigured()` |
| 6 | **AI summary** — Gemini / OpenRouter / Claude radio + that provider's fields (shared composable `AnalyzerProviderFields`); Gemini and OpenRouter have "Choose from list" (models fetched on tap, recommended on top). In every provider section a key typed but not saved is saved by Save / Test connection; Save checks the connection in the background (a failure after leaving the screen becomes a notification); no key at all shows "No API key entered" | yes | analyzer `isConfigured()` |
| 7 | **Starting policy** — three cards: "Process every call automatically" (first), "Process unknown & spam callers automatically" and "Only when I tap Transcribe". Notes that calls under 5 seconds are skipped (automatic and bulk; `BulkPlan.MIN_CALL_MS`) | yes | always (preselected from the current policies) |
| 8 | **Existing calls** — "Process the calls you already have?" None for now (default) / The last 30 days / All of them, each with its count and estimate (`BulkEstimator`; the selected one shows the full estimate) and no extra button: **tapping Next starts the chosen run** (a toast says it's processing in the background; the step registers its Next action via `StepContext.setOnNext`). "None for now" + Next just moves on. Above the choices, **"Try it on your latest call"** processes the newest call alone and shows its summary / transcript in place (or "Show its result" if it's already done). While a run is going the step shows its live progress and says it runs in the background — tap Next or close the app. Without transcription set up it only says how to do it later (select on the call list) | yes | always |
| 9 | **Back up to Google Drive** (optional) — one sentence + the same "Back up to Google Drive" / "Include recordings" switches as Settings → Google Drive backup (shared composable `DriveBackupToggles`); turning it on runs the Google sign-in | yes | Drive backup on (and not waiting for sign-in) |
| 10 | **Done** — checklist summary of the above, "Open my calls" | — | — |

Bottom bar on every step: Back · Skip (if skippable) · Next. A thin progress bar + "Step n of 10" on top.

The current step is saved (`OnboardingProgress`, SharedPreferences "onboarding"), so if the app is closed or killed
mid-setup it reopens on that step instead of Welcome; it's cleared when setup finishes.

### Starting policy mapping (kept thin — policies are being redesigned elsewhere)
Pure functions `StartingPolicy.groupUpdates(choice, policies)` and `current(autoEnabled, policies)` (unit-tested):
- **All** (Dec 2026): `autoEnabled = true`; all four caller-type policies → `transcribe = summarize = true`.
- **Automatic**: `autoEnabled = true`; caller-type policies SPAM_FRAUD, UNKNOWN_NUMBER, PRIVATE → `transcribe = true`;
  CONTACT → `transcribe = false`.
- **Manual**: `autoEnabled = false`, policies untouched.
Contact and contact-group policies are never touched. The preselected card: auto off → Manual; every caller type
transcribes → All; otherwise Automatic.

`READ_CONTACTS` is optional and asked in the Permissions step (Dec 2026): Samsung writes caller-ID names
(businesses, tagged numbers) into recording file names exactly like contact names, and only the contacts tell
them apart (`detect/CallerNames.kt`, kind `CALLER_ID` → *Unknown numbers*). It also powers contact-group policies,
where it is still asked in context too. Not granted → `Recommendation.CONTACTS` in Settings
(`SetupStatus.contactsGranted`), a line on the Done step; it never blocks Next and isn't in the banner.
- **Manual only**: `autoEnabled = false`; group policies untouched.
- Only written when the user picks an option; skipping changes nothing. Preselection: `autoEnabled` false → Manual, else Automatic.

## State & persistence (`data/Settings.kt`)
- `onboardingDone: Boolean` — set when the user reaches/finishes the Done step (or taps "Skip setup" on Welcome).
  Default for **existing installs**: `true` if DataStore already holds saved settings (so upgrading users are not
  forced through it), `false` on a fresh install.
- `setupBannerDismissed: Boolean` — the user closed the call-list banner. Reset by "Run setup again".
- Step completion is **computed live**, not stored: pure `SetupStatus(audio, notifications, recordings,
  battery, transcriber, analyzer)` → `isDone(step)`, `missingRequired()`, `firstIncomplete()` (unit-tested).
  Required for the banner: audio permission, notifications, transcription provider.

## Entry points / re-running
- `MainActivity`: if `!onboardingDone` **or** audio permission is missing → onboarding (audio missing after setup
  opens directly at step 2). Otherwise the normal `NavHost`.
- Settings → **Run setup again** → `setup` route (starts at Welcome, finishing pops back).
- Call list: small banner "Setup incomplete: notifications off · transcription not set up" with **Finish setup**
  (opens the flow at the first incomplete required step) and ✕ (dismiss). Shown only when `onboardingDone` and
  something required is missing.
- Debug builds: `adb shell am broadcast -n app.callscribe/.debug.DebugReceiver -a app.callscribe.DEBUG_ONBOARDING`
  sets `onboardingDone = false` (forces the flow without clearing data).

## Keeping onboarding current (rule for every change)
Any change that **adds or changes a runtime permission, a provider, a setting the user must configure, or a policy
default** must, in the same change:
- update the flow — `SetupStep` (+ `SetupStatus` if it needs a new fact) in `ui/SetupState.kt`, `SetupStep.ui()` and
  the step composables in `ui/Onboarding.kt`, the shared provider composables `TranscriptionProviderFields` /
  `AnalyzerProviderFields` in `ui/ProvidersScreen.kt`, and `StartingPolicy` for policy defaults;
- update `SetupStateTest` and this document;
- say in the final report what changed in onboarding, or why nothing was needed.

## Out of scope
Localised (Hebrew) strings — the app UI is English today; the layout uses start/end so it mirrors correctly in RTL.
