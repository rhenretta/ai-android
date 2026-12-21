# Joan on Android

The Android app keeps the existing `com.personal.pixelagent` identity, notification listener, conversation observer, widget and Room database. Joan on the Jetson handles conversation and notification decisions. The phone never needs a model API key. Previous Pixel Agent chats stay in the local database and are excluded from shared Chat.

**Today** shows active alerts and held updates from the phone’s current calendar day. **Clear** here only clears today’s held items. Open **History** to browse or search earlier days, including previously cleared items still on the phone. Blocked items stay in **Review spam**. The held notification summary opens **All held** across dates.

Swipe an alert or held item left or right in **Today** or **All held** to dismiss just that notification. **Undo** restores it in Joan without sounding another alert. Dismissal keeps the record for History and leaves future screening rules unchanged.

Type to the same Joan who runs on the Jetson. **Chat** shows the shared conversation. Typed replies stay silent. Voice answers play on the phone or its connected headset.

Notification filtering continues while the phone is locked. When you unlock with Joan open, Chat and the visible For You feed refresh automatically. If Joan is in the background, the refresh waits until you return. Unlocking never sends a draft or repeats a phone action.

## For You

Choose **For You** in the bottom navigation bar for news matched to your interests. Joan uses your preferences, past conversations and reading feedback. Popularity alone won’t put a story in your feed. Stories show the publisher, date, topic and a short reason for the recommendation. If nothing matches, Joan leaves the feed empty. During a background update, new stories appear below the ones you’re reading. Tap **Refresh** to see Joan’s latest ordering.

Tap a headline or **Read** to open the publisher. **Ask Joan** prepares an editable draft in Chat and waits for you to send it. Bookmark a story to keep its summary and link in **Saved**, available offline. Open Saved with the bookmark button beside Refresh, then tap **Feed** or use Android’s Back gesture to return to your place. Hide removes a story and offers Undo.

Joan uses saves, removals, hides and undo actions to improve recommendations. A successful link launch gives Joan a weak interest signal. The app cannot tell whether you read the article. Feedback sends the story identifier, action and a unique event key to your paired Jetson. Pending feedback stays encrypted with your bookmarks on the phone and syncs on reconnect without reopening links. Existing bookmarks and hidden IDs sync once when you first visit For You after upgrading. Unpairing clears this local library and any pending feedback. For You and feedback sync are unavailable in Private Mode. Browsing leaves Today, notification rules and spoken briefing history unchanged.

## Connect the phone

See the [Jetson companion guide](https://github.com/rhenretta/joan.jetson/blob/master/docs/MOBILE.md) for home readouts, connection checks and automatic firewall updates. The [For You guide](https://github.com/rhenretta/joan.jetson/blob/master/docs/MOBILE_RECOMMENDATIONS.md) explains how Joan identifies interests and ranks articles.

1. Connect the Pixel and the Jetson to the internet. The app accepts only `wss://joan.ciclops.io:443/mobile`. AWS relays the connection to Joan on the Jetson. The app checks the Jetson certificate against the pairing invitation and rejects redirects.
2. Start pairing from a private terminal. Include `--readouts` to let Joan request unseen items after verifying the speaker at home. Searching text history also requires a separate switch on the phone. Omit the flag to pair without home readouts.

   ```sh
   ssh -t joan-jetson 'cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing pair --readouts'
   ```

3. On **Today**, choose **Pair with Joan** → **Scan QR code**. You can also choose **Open file or image** or paste the entire invitation from `pair --json`. Check that the phone shows `joan.ciclops.io`, tap **Pair**, then type the six digits shown on the phone into the Jetson terminal. Keep the terminal and invitation private. Invitations expire after five minutes. If pairing fails, generate a fresh invitation.
4. Choose **Allow notification access** and **Allow alerts**. In **Settings**, turn on **Review notifications**. Check that Android allows the important alerts, silent alerts and summary channels. Without a pairing or permission to post replacements, eligible notifications stay in the Android shade.
5. Check for **Connected**. Try typing a follow-up to an ordinary question you asked at home. Repeat on cellular with Wi-Fi off.

Android protects the pairing credentials with Keystore-backed encrypted preferences. If an earlier installation shows a different server address or the Jetson certificate changed, select **Settings** → **Unpair this phone**, then use a fresh pairing invitation. If a phone is lost, revoke it on the Jetson. Use the device ID returned by the first command.

```sh
ssh joan-jetson 'cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing list'
ssh joan-jetson 'cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing revoke DEVICE'
```

**Unpair this phone** removes its local credentials. Revocation at the Jetson also denies access with previously issued credentials.

For a debug build on a trusted development Mac, `python3 scripts/pair_joan.py --readouts` can deliver the one-time invitation directly over an authorized ADB connection. Keep the phone unlocked and type the digits shown by the app into the terminal. Only the invitation enters the app's private no-backup directory. The phone deletes it before pairing and receives its credentials directly from Joan. Use `ANDROID_SERIAL` to select a device and `ADB_SERVER_PORT` for a nonstandard local ADB server.

## How screening works

In **Settings**, use **Phone rules** to change future screening and **Recent decisions** to inspect Joan’s choices. Under **Optional access**, choose which signals to share with the app from Contacts, Texts, Call history and Calendar. **Conversation detection** opens Android’s Accessibility settings.

Android can start the original sound before a listener receives the notification. Joan leaves quiet items, calls, alarms, ongoing services and unreadable content alone. For an eligible item, the phone saves it before requesting cancellation and keeps the source app's temporary open and reply actions.

For screening, the phone sends the current notification, relevant rules and limited signals such as a starred contact or recent interaction. It keeps raw contact notes, SMS history, call records, calendar titles, screen transcripts and old chat history out of screening requests. Joan can use her configured model provider. Provider processing is separate from the history Joan saves.

- **Alerts** include direct messages by default, unless they are spam or a matching rule holds them. Android's Do Not Disturb settings apply. Opening a conversation can clear its matching messages when conversation detection is enabled.
- **Held** collects routine updates quietly. Expand a notification to see the full message, the reason, and correction options. Clearing the digest affects the versions you reviewed.
- **Spam** keeps blocked items available to search, rescue or delete. Moving one item and setting a rule for future items are separate actions.
- **Phone rules** and Undo work offline. For an exact rule use wording such as `Hold messages from 'Maya' in 'Chat' containing 'order'.` The phone checks all these conditions locally. If Joan misses the screening deadline and no unambiguous exact rule matches, messages alert and other eligible items appear in Held as unreviewed.
- **Sender alerts** can span messaging apps. Ask in Chat, “Alert me when Alex or Taylor messages me in any app.” Check the names and confirm on the phone. Review the rule under **Today → Rules**. The phone matches exact display names locally, including group authors when available. Two people with the same display name both match. More specific app or thread rules still apply. A relationship saved in conversation alone doesn’t create a phone rule.
- **Replies** require confirmation of the recipient and message. A successful handoff to the source app does not confirm delivery. If the Android action has expired, open the source app. If a conversation request is interrupted, check Chat and the affected device before repeating it. Joan checks an uncertain text request by ID without resending it.

With home readouts enabled, each new home conversation needs a match to the enrolled speaker. A recording of the owner could pass that check. Android returns up to 20 unseen items on demand and excludes spam. The Jetson may report the phone unavailable during deep sleep or an outage. It does not schedule a readout for later.

## Home text history

To ask the home speaker about earlier texts, use a phone paired for readouts and enroll your voice on the Jetson. On the phone, open **Settings → Optional access** and allow **Texts** for SMS and MMS, and **Contacts** for names. Turn on **Home text history** in **Settings → Conversation**. It starts off, including after an upgrade from a version without this switch. Unpairing or replacing the pairing clears this permission.

Tap **Check access** to test the phone’s local sources. The check shows availability only. It sends nothing to Joan or OpenAI. “Saved notifications available” means the local database is accessible. It cannot verify that every app posts a readable notification.

Ask the home speaker “How many texts did I get today?” or “Read my texts from Maya yesterday.” When Joan asks you to confirm a contact or keep reading, you can say “Yes” without another voice check. Someone nearby could also answer that prompt. A new conversation requires a fresh voice match. The phone searches received SMS, text parts of received MMS and eligible saved message notifications. A recent search covers seven calendar days on the phone. RCS coverage depends on what the phone makes available. Outgoing messages and attachments are excluded. Searches leave read status unchanged.

You can give Joan a first name, surname, saved nickname or part of a name. When Joan has a family clue from her memory, she can check contacts without fetching messages and ask you to confirm. For an uncertain match the phone may return up to three candidate names with contact references. Choose by name or say “the second one.” For identical names, Joan may ask for the last four digits. The phone checks the digits locally.

For a readout the phone sends matching names, times and up to three excerpts at a time to the paired Jetson. OpenAI processes spoken excerpts for speech. A count request returns no message bodies. Joan remembers confirmed family names and relationships in her graph. She keeps phone-specific contact references separately and the phone rechecks them on later searches.

Home lookups work while the phone is locked and independently of Private Mode. Turn off **Home text history** to revoke these lookups. If connected, the phone also asks the home speaker to stop any pending text readout. This cannot recall excerpts already sent. Ordinary unseen notification readouts remain separate.

Joan reconnects when the phone switches networks or Android restores network access. The home speaker can check whether the app is responding and whether **Home text history** is on without opening your messages or contacts. During a lookup the app can keep the processor awake for up to five seconds with the screen off. An interrupted request needs a fresh question.

## Voice and privacy

Start a voice session with the microphone, widget or **Talk** action. Speak and pause for an answer. The phone detects the end of a turn and sends up to about 24 seconds of speech. Speak again to interrupt playback, or use Mute or Stop.

For hands-free use, open **Settings** on the paired phone and enable **Listen for “Hey Joan”**. Allow microphone access and notifications. The phone checks the phrase locally with openWakeWord and an exact Vosk phrase check. The two-second wake buffer stays in memory on the phone. Say “Hey Joan,” wait for a short vibration, then speak your request. Joan returns to listening for the phrase after answering. Tap **Stop** on the ongoing notification to turn listening off. Re-enable it after restarting the phone.

On the locked phone, Joan answers general questions only. Unlock for private details, device actions or any voice request in Private Mode. Locking the phone ends a voice session started while unlocked.

Enable **Private Mode** in Settings before starting a private conversation. Private turns use temporary context, stay out of shared Chat, and clear on exit. Private Mode does not erase notification records or control the model provider's retention policy.

## Build and upgrade

Use JDK 17, Android SDK 34, Build Tools 34.0.0 and Python 3. The app supports Android 13 and later.

On a fresh checkout, sync the wake models **before building**. Run the following commands from the Android repository root. The sync script needs `rsync`, `shasum` and a working `joan-jetson` SSH alias. It copies the three ONNX files and the Vosk English model from `~/joan.jetson/models` on the Jetson into `app/src/main/assets/wake/` and verifies their checksums. These assets stay out of Git and ship in the APK.

```sh
./scripts/sync_wake_models.sh
./gradlew testDebugUnitTest assembleDebug
python3 scripts/check_native_pages.py app/build/outputs/apk/debug/app-debug.apk
```

The APK packages arm64 and x86-64 libraries. The deployment script checks the ZIP entry offsets, ELF LOAD alignment and GNU_RELRO boundaries against [Android's 16 KB page requirements](https://developer.android.com/guide/practices/page-sizes). On Android versions reporting it, verify `pageSizeCompat=0` in `adb shell dumpsys package com.personal.pixelagent` after an in-place update.

Use an authorized Pixel over ADB. If multiple phones are connected, set `ANDROID_SERIAL` to the intended device. Test the upgrade on a copy before replacing live screening. Keep the original signing key and any existing backups. The preflight saves the installed base APK under `app/build/previous-joan.*` and checks the signing certificate and version. This APK contains no user data. Keep a separate copy outside the build directory for rollback.

```sh
./scripts/deploy_and_grant_pixel.sh --check
./scripts/deploy_and_grant_pixel.sh
```

The installer updates in place without clearing data. Run with `--grant` only when you intend to enable the optional Android context permissions, microphone, notification access and accessibility observer via ADB. A certificate mismatch or attempted downgrade stops the install. Keep the existing installation intact if a check fails. For rollback, rebuild the previous source with the matching key and a compatible version code, then verify the local database and grants before resuming screening.

The unit tests exercise simulated requests and Android policies. Verify the signed upgrade, permissions, notification sound and read state, local recovery, actual Wi-Fi and cellular latency, voice routes, locked wake, battery use, private sessions, revocation and readouts on the devices before relying on them.
