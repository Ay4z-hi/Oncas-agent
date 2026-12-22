# Ahian

Ahian is an Android agent app. It runs on a small on-device core and calls a cloud
LLM with your own API key (BYOK). Ahian can read the screen, tap, type, scroll and
open apps through an Android Accessibility Service. It remembers local facts, listens
for "Hey Ahian", and speaks its answers.

- Kotlin + Jetpack Compose (Material 3), Coroutines, OkHttp, org.json
- minSdk 26, compileSdk 34, targetSdk 34, Java/Kotlin target 17
- No annotation processors: SQLite via `SQLiteOpenHelper`, no KSP, no Room

## What is inside

| Part | File |
| --- | --- |
| Encrypted BYOK vault (AES-256-GCM) | `app/src/main/java/com/ahian/agent/data/ApiKeyVault.kt` |
| Local memory database | `app/src/main/java/com/ahian/agent/data/AhianMemoryDb.kt` |
| Phone control service | `app/src/main/java/com/ahian/agent/access/AhianAccessibilityService.kt` |
| Tool registry, MCP client, safety gate | `app/src/main/java/com/ahian/agent/tools/McpToolRegistry.kt` |
| Cloud agent loop | `app/src/main/java/com/ahian/agent/llm/LlmClient.kt` |
| Voice, wake word, TTS | `app/src/main/java/com/ahian/agent/voice/` |
| 3-tab UI | `app/src/main/java/com/ahian/agent/MainActivity.kt` |

## Setup on the phone

1. Install the APK.
2. Open **Ahian** and grant Microphone and Notification permissions on the Agent tab.
3. Turn on the Ahian Accessibility Service in **Settings > Accessibility**.
4. Allow the battery optimization exemption so the wake service is not killed.
5. Open the **BYOK** tab and pick OpenAI, Gemini, OpenRouter or a custom
   OpenAI-compatible URL. Add the API key, base URL and model. Tap **Save**, then
   **Test Connection**.
6. Optional: add a remote MCP server URL (JSON-RPC `tools/list` and `tools/call`).
7. Type a command on the Agent tab, or turn on "Hey Ahian" listening.

High-risk actions (payments, deleting files or accounts, messages to new recipients)
stop and wait for an in-app confirmation.

## Build

```bash
gradle assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

GitHub Actions builds it on every push to `main` and uploads it as an artifact.
A `v*` tag also attaches the APK to a GitHub Release.

## On-device AI budget

Default speech uses Android's built-in `SpeechRecognizer` and `TextToSpeech`, so it
adds no APK size. `OnDeviceModelCatalog` holds the optional download slot:
a Sherpa-ONNX / openWakeWord keyword model (~2-5 MB) and a quantized offline STT
model (~40-75 MB). Total budget is under 90 MB and is not bundled in the base APK.

## Safety

- Keys stay in `EncryptedSharedPreferences`. Nothing is sent anywhere except the
  provider you configure and your optional MCP server.
- Backups are disabled (`android:allowBackup="false"`).
- Never commit keys or keystores. See `.gitignore`.
