# Pixel Agent — On-Device AI Notification Gatekeeper & Live Voice Assistant

A standalone Android application (`com.personal.pixelagent`) built for Pixel devices (`minSdk 34`, `targetSdk 34`) in Kotlin and Jetpack Compose Material 3. Pixel Agent triages notifications and provides a voice and text assistant using the OpenAI API from the handset. Text chat and notification triage use the Responses API with `store: false`.

---

## Key Capabilities

### 1. Notification Triage and Summary
- **Direct texts**. One-to-one SMS, RCS, and chat messages alert by default, including routine messages without a deadline. Spam is filtered, and an explicit user rule can send matching texts to the summary.
- **Do Not Disturb and sound**. New messages that pass through triage can alert on the Important alerts channel. Pixel Agent checks Android's Do Not Disturb filter when the source notification arrives and when the alert is posted. Android may start playing the source alert before the notification listener runs.
- **System and informational notifications**. Charging, weather, calls, alarms, ongoing services, and quiet status notifications stay in the Android shade.
- **Notification updates and summaries**. Messages in the same app and conversation update one alert card. Changes to notification actions update silently. Alerts show the original title and message text, with an optional shorter preview for messages over 500 characters. Expand the shade preview for held messages or open **Notification summary** to read every held item in full.
- **Dismissal**. Swiping an alert clears the corresponding active records in Pixel Agent. Swiping the held digest or tapping **Clear** clears the version of the digest you saw.
- **Active Reasoning & Strict Conjunctive Scope**: Uses **`gpt-6.1-terra`** via the Responses API (`/v1/responses`). Controls offers **`gpt-6-luna`** and `low` (default), `medium`, and `high` reasoning effort. Every structured triage verdict generates `rationale` **before** committing to `tier` (`URGENT`, `SUMMARY`, or `SPAM`) and verifies all conditions of learned rules (exact sender, app/thread, and topic) conjunctively so sender-scoped rules are never misapplied across different contacts.
- **Parallel On-Device Relationship Context**: `CommunicationContextEngine` enriches triage in parallel using Contacts (starred status, relationship labels, notes), SMS/RCS engagement history, recent Call Logs, nearby Calendar events, and observed in-app chat context.
- **Fail-Fast & Explicit Fail-Open Safety**: Never conceals API/network errors or silently drops human messages—if triage fails or times out, direct messages pass through visibly and surface exact diagnostics in the Epistemic Reasoning Audit log.

### 2. Automatic Seen-Message Clearing & Active-Thread Suppression
- **Direct In-App Thread Detection (~250ms)**: `ActiveScreenContextService` and `SeenMessageTracker` detect when you open a conversation directly inside Google Messages (SMS & RCS) or any third-party chat app (requiring an active compose/reply field + matching thread header so viewing an inbox list never prematurely clears unread threads) and automatically dismiss the corresponding status-bar alert and Live Summary item.
- **Telephony Read-State Sync**: Observes `Telephony.MmsSms` / `Telephony.Sms` via `ContentObserver` so texts marked read from Google Messages for Web or a paired watch also clear automatically.
- **Open threads**. Pixel Agent suppresses its own alert when the conversation is already open on your unlocked screen.

### 3. Autonomous Rule & Semantic Memory Lifecycle
- **Full Agentic CRUD in Voice & Text**: Supports `list_memories`, `remember_preference_or_fact`, `update_memory`, and `delete_memory` across both Text Chat (`TextChatOrchestrator`) and Realtime voice (`LiveVoiceForegroundService`).
- **In-Place Rule Editing & Semantic Indexing**: Refines existing rules in place (`update_memory`) instead of creating conflicting duplicate rules, indexing 768-dimensional L2-normalized embeddings via `text-embedding-3-small`. Existing memories keep their text and are reindexed when semantic search needs them.
- **Transparent Receipts & 1-Tap Undo**: Every rule creation, edit, deletion, voice switch, or notification reclassification posts an inline receipt card with 1-tap **Undo**, alongside full manual create/edit/delete controls in the **Rules & Memories** sheet.

### 4. Synchronous Live Voice & Dynamic Voice Persona Catalog
- **Full-Duplex Audio (`gpt-realtime-2.1`)** streams 24 kHz PCM audio in both directions over the OpenAI Realtime WebSocket, with live transcripts and speech interruption.
- **Anywhere Access**: Launchable from the 4x1 home-screen **Pixel Agent** widget (`AgentVoiceWidgetProvider`), the persistent Live Summary `Talk` action, or the morphing workspace composer (`VoiceOverlayActivity`).
- **Self-Configuring Voice Catalog**: `search_available_voices` finds built-in OpenAI Realtime voices, and `switch_agent_voice` reconnects an active session with the selected voice. The default voice is `marin`.

### 5. Private Mode (Voice & Text)
- **Natural-Language Entry & Exit**: Ask by voice or text to enter or exit Private Mode (`set_private_mode`), or toggle it from workspace controls, displaying an unmistakable purple Private Mode indicator across the workspace, floating voice overlay, notification, and widget.
- **Permanent Session Erasure**: Exiting Private Mode permanently deletes every SQLite conversation turn, temporary memory, and non-triage trace from the entry request through the exit request, runs `PRAGMA wal_checkpoint(TRUNCATE)`, and resets the active Realtime session. API requests remain subject to [OpenAI API data controls](https://developers.openai.com/api/docs/guides/your-data).

---

## Project Structure

```text
app/src/main/java/com/personal/pixelagent/
├── PixelAgentApp.kt                 # Dependency container & app lifecycle initialization
├── agent/
│   ├── AgentToolExecutor.kt         # Rationale-first tool schemas & execution (Responses and Realtime)
│   ├── TextChatOrchestrator.kt      # Multi-turn Responses API chat & live rule context injection
│   └── TriageContract.kt            # Structured JSON triage schema & conjunctive rule-scope contract
├── context/
│   ├── ActiveScreenContextService.kt# Accessibility observer for seen-message clearing & chat thread context
│   ├── CommunicationContextEngine.kt# Parallel Contacts, SMS, Call Log, Calendar & thread dossier builder
│   └── SeenMessageTracker.kt        # Auto-dismissal of seen threads, Telephony observer & active-thread suppression
├── data/
│   ├── local/                       # Room database (WAL), entities & DAO
│   ├── memory/                      # 768-d L2-normalized embedding math & semantic MemoryRepository
│   └── settings/                    # Android Keystore EncryptedSharedPreferences & ADB key provisioning receiver
├── gatekeeper/
│   ├── ActionIntentCache.kt         # PendingIntent & inline RemoteInput quick-reply cache
│   ├── BurstCoalescer.kt            # Per-thread notification burst coalescing
│   ├── GatekeeperNotificationListener.kt # Captures eligible notifications by Android key
│   ├── NotificationInterceptionPolicy.kt # Preserves system and quiet informational notifications
│   ├── NotificationChannelsManager.kt    # DND-aware alerts and a silent digest preview
│   ├── NotificationTriageEngine.kt  # End-to-end triage pipeline & explicit fail-open handling
│   └── ZenModeController.kt         # Removes the former app-owned quiet rule on upgrade
├── network/
│   ├── OpenAiApiException.kt       # Provider errors with sanitized display messages
│   ├── OpenAiEmbeddingClient.kt    # text-embedding-3-small REST client (768 dimensions)
│   ├── OpenAiResponsesClient.kt    # Text chat, tool calls, and structured triage
│   ├── OpenAiRealtimeWebSocketClient.kt # Realtime audio and voice/privacy reconnects
│   └── OpenAiVoiceCatalog.kt       # Built-in Realtime voice lookup and validation
├── observability/
│   └── TraceLogger.kt               # Epistemic reasoning_rationale & stack-trace audit logger
├── ui/                              # Compose Material 3 workspace, VoiceOverlayActivity, Rules & Controls sheets
├── voice/                           # AudioDuplexController & LiveVoiceForegroundService
└── widget/                          # 4x1 home-screen AppWidget provider
```

---

## Prerequisites & Setup

1. **Toolchain**:
   - JDK 17 (`openjdk@17`)
   - Android SDK (`platforms;android-34`, `build-tools;34.0.0`, `platform-tools`)
2. **OpenAI API Key**:
   - Copy `.env.example` to `.env` (git-ignored) for automatic encrypted provisioning during deployment:
     ```bash
     cp .env.example .env
     # Set OPENAI_API_KEY=... inside .env
     ```
   - Or paste your key in 1 tap from the clipboard inside the app's **Setup** / **Controls** screen (stored in Android Keystore `AES256_GCM` `EncryptedSharedPreferences`).

---

## Build, Test & Deploy to Pixel

Run the JVM unit test suite:

```bash
./gradlew testDebugUnitTest
```

The script builds and installs the debug APK on a connected Pixel over USB or Wireless Debugging (`adb`), grants runtime permissions, enables the Notification Listener and active thread observer, and launches the app.

```bash
./scripts/deploy_and_grant_pixel.sh
```
