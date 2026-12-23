# Ahian

Ahian is an Android agent app. It runs on a small on-device core and calls a cloud
LLM with your own API key (BYOK). Ahian can read the screen, tap, type, scroll and
open apps through an Android Accessibility Service. It remembers local facts, listens
for "Hey Ahian", speaks short answers, and shows a thin ring around the front camera
with a virtual mouse pointer while it works.

- Kotlin + Jetpack Compose (Material 3), Coroutines, OkHttp, org.json
- minSdk 26, compileSdk 34, targetSdk 34, Java/Kotlin target 17
- No annotation processors: SQLite via `SQLiteOpenHelper`, no KSP, no Room

## What is inside

| Part | File |
| --- | --- |
| Encrypted BYOK vault (AES-256-GCM) | `app/src/main/java/com/ahian/agent/data/ApiKeyVault.kt` |
| Local memory database | `app/src/main/java/com/ahian/agent/data/AhianMemoryDb.kt` |
| Phone control service, fuzzy app match | `app/src/main/java/com/ahian/agent/access/AhianAccessibilityService.kt` |
| Tool registry, MCP client, safety gate | `app/src/main/java/com/ahian/agent/tools/McpToolRegistry.kt` |
| Cloud agent loop, model list | `app/src/main/java/com/ahian/agent/llm/LlmClient.kt` |
| Voice, wake word, push-to-talk, TTS | `app/src/main/java/com/ahian/agent/voice/` |
| Offline models, model store, Sherpa-ONNX engine | `app/src/main/java/com/ahian/agent/voice/ModelStore.kt`, `SherpaOnnxEngine.kt` |
| Instant local command router | `app/src/main/java/com/ahian/agent/tools/OfflineCommandRouter.kt` |
| Quick Settings tile | `app/src/main/java/com/ahian/agent/service/AhianTileService.kt` |
| Notch ring, caption, virtual cursor | `app/src/main/java/com/ahian/agent/ui/AhianOverlayService.kt` |
| 3-tab UI | `app/src/main/java/com/ahian/agent/MainActivity.kt` |

## Setup on the phone

1. Install the APK.
2. Open **Ahian** and grant Microphone and Notification permissions on the Agent tab.
3. Turn on the Ahian Accessibility Service in **Settings > Accessibility**.
4. Tap **Allow** on **Display over other apps** so the ring and cursor can draw.
5. Allow the battery optimization exemption so the wake service is not killed.
6. Open the **BYOK** tab and pick OpenAI, Gemini, OpenRouter or a custom
   OpenAI-compatible URL. Add the API key, then tap **Fetch models** and pick one.
   Tap **Save**, then **Test connection**.
7. Optional: add a remote MCP server URL (JSON-RPC `tools/list` and `tools/call`).
8. Type a command on the Agent tab, hold the **Hold** button to talk, or turn on
   "Hey Ahian" listening.

High-risk actions (payments, deleting files or accounts, messages to new recipients)
stop and wait for an in-app confirmation.

## Phase 2 features

- **Clean input.** Keys, base URLs and model names are stripped of spaces and newlines
  on save and on every request, so providers no longer answer HTTP 400
  "unexpected model name format". **Test connection** saves and tests the live field
  values. **Fetch models** reads `{baseUrl}/models`, or Gemini's
  `/v1beta/models?key=...`, and shows a picker. The Gemini preset uses
  `gemini-3.5-flash-lite`.
- **Voice acts, it does not echo.** A command heard after "Hey Ahian" goes straight
  into the agent loop. A short ack ("On it.") plays at once while the cloud call runs,
  and the reply is one or two short sentences.
- **Better speech.** Online recognition (`EXTRA_PREFER_OFFLINE = false`), partial
  results, a longer silence window, automatic retry on `ERROR_NO_MATCH` and
  `ERROR_SPEECH_TIMEOUT`, and a **Hold** button for push-to-talk.
- **Fuzzy app names.** `open_app` ignores filler words and spaces, then scores
  installed apps with substring and Levenshtein similarity. "gem and i", "geminai"
  and "son ara" all reach Gemini and Sonara. The app list is cached and put in the
  system prompt, and the new `list_installed_apps` tool returns it.
- **Untouchable overlay.** `AhianOverlayService` draws with `TYPE_APPLICATION_OVERLAY`
  and `FLAG_NOT_TOUCHABLE`, so every touch goes to the app underneath. It draws a
  thin flat ring around the camera cutout that breathes while Ahian works, a caption
  at 50% opacity under the ring, and a flat cursor that slides to each tap with a
  small ripple. **Preview overlay & cursor** on the Agent tab tests both at once.
- **Flat UI.** Matte dark surfaces (`#0B0B0C` background, `#141416` cards,
  `#1C1C1F` inputs, `#262629` hairlines), one neutral accent (`#E4E4E7`), no
  gradients or glows, smooth tab crossfade, and a calm pulse while listening.

## Build

```bash
gradle assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

GitHub Actions builds it on every push to `main`, on pull requests and on `v*` tags,
and uploads it as an artifact. A `v*` tag also attaches the APK to a GitHub Release.

## Phase 3 features

- **Offline voice models (optional).** Open the **BYOK** tab, section **Offline voice
  models**. Two rows: the wake word model (Sherpa-ONNX keyword spotting, about 15 MB)
  and the offline speech-to-text model (streaming Zipformer, about 55 MB). Each row has
  one-tap **Download** with a real progress bar and size indicator, and **Delete**.
  Models go to app-private storage and are never bundled in the APK. Total about 70 MB,
  under the 90 MB budget.
- **Offline listening.** When both models are on the phone, `SherpaOnnxEngine` records
  16 kHz PCM with `AudioRecord`, feeds the keyword spotter and only wakes on "ahian" or
  the phonetic aliases "hey ahian", "ahiyan", "aayan", "ayon". After the wake word it
  records the command, stops at about 800 ms of silence, transcribes on the phone and
  sends the words straight into the same `AgentController.runCommand` the typed command
  uses. Nothing is displayed or repeated back. Listening is muted while Ahian speaks,
  plus a 400 ms cooldown.
- **Instant local commands.** `OfflineCommandRouter` answers simple commands in a few
  milliseconds with no network and no API cost: `open <app>` (fuzzy, so "gem and i"
  opens Gemini), `go home`, `go back`, `recents`, `scroll up/down`, `volume up/down`,
  `mute`, `flashlight on/off`. Multi-step commands still go to the cloud model.
- **Smaller screen payload.** `read_screen_tree` sends short keys (`t`, `d`, `c`, `e`,
  `x`, `y`) and drops empty decorative nodes. The provider call uses `temperature 0.2`
  and `max_tokens 256`. The installed app list is cached in memory and refreshed on
  install or uninstall.
- **Cursor.** A 21dp flat arrow (`#F4F4F5`, `#0B0B0C` 1.25dp outline) with a 9.5sp
  lowercase "ahian" label above the tip. It moves on a slightly curved path with a
  small hand-like wobble and a spring settle in 240-320 ms, then taps. The cursor and
  the ring stay hidden while idle and only fade in for a command.
- **Quick Settings tile.** Add the **Ahian** tile to the shade. One tap turns listening
  on or off over any app.

## On-device AI budget

Default speech uses Android's built-in `SpeechRecognizer` and `TextToSpeech`, so it
adds no APK size. The optional offline models are downloaded on demand (about 15 MB
keyword spotting + about 55 MB streaming STT). The Sherpa-ONNX engine has a clean
binding point in `SherpaBridge`: add the Sherpa-ONNX Android library and set
`SherpaBridge.spotterFactory` and `transcriberFactory`. Without it the wake service
stays on Android's `SpeechRecognizer`.

## Safety

- Keys stay in `EncryptedSharedPreferences`. Nothing is sent anywhere except the
  provider you configure and your optional MCP server.
- The overlay cannot take touches or focus. It only draws.
- Backups are disabled (`android:allowBackup="false"`).
- Never commit keys or keystores. See `.gitignore`.
