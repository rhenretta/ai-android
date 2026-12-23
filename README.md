# Joan on Android

The Android app keeps the existing `com.personal.pixelagent` identity, notification listener, conversation observer, widget and Room database. Joan on the Jetson handles conversation and notification decisions. The phone never needs a model API key. Previous Pixel Agent chats stay in the local database and are excluded from shared Chat.

**Today** shows active alerts and held updates from the phone’s current calendar day. **Clear** here only clears today’s held items. Open **History** to browse or search earlier days, including previously cleared items still on the phone. Blocked items stay in **Review spam**. The held notification summary opens **All held** across dates.

Swipe an alert or held item left or right in **Today** or **All held** to dismiss just that notification. **Undo** restores it in Joan without sounding another alert. Dismissal keeps the record for History and leaves future screening rules unchanged.

Type to the same Joan who runs on the Jetson. **Chat** shows the shared conversation. Typed replies stay silent. Voice answers play on the phone or its connected headset.

To [send a text from the Jetson](#sending-personal-texts), set up your primary phone once. It can stay locked. If Joan reports an uncertain send, [check what the phone confirmed](#did-my-text-go-through) before repeating the request.

Notification filtering continues while the phone is locked. When you unlock with Joan open, Chat and the visible For You feed refresh automatically. If Joan is in the background, the refresh waits until you return. Unlocking never sends a draft or repeats a phone action.

## For You

Choose **For You** in the bottom navigation bar for news matched to your interests. Joan uses your preferences, past conversations and reading feedback. Popularity alone won’t put a story in your feed. Stories show the publisher, date, topic and a short reason for the recommendation. If nothing matches, Joan leaves the feed empty. During a background update, new stories appear below the ones you’re reading. Tap **Refresh** to see Joan’s latest ordering.

Tap a headline or **Read** to open the publisher. **Ask Joan** prepares an editable draft in Chat and waits for you to send it. Bookmark a story to keep its summary and link in **Saved**, available offline. Open Saved with the bookmark button beside Refresh, then tap **Feed** or use Android’s Back gesture to return to your place. Hide removes a story and offers Undo.

Joan uses saves, removals, hides and undo actions to improve recommendations. A successful link launch gives Joan a weak interest signal. The app cannot tell whether you read the article. Feedback sends the story identifier, action and a unique event key to your paired Jetson. Pending feedback stays encrypted with your bookmarks on the phone and syncs on reconnect without reopening links. Existing bookmarks and hidden IDs sync once when you first visit For You after upgrading. Unpairing clears this local library and any pending feedback. For You and feedback sync are unavailable in Private Mode. Browsing leaves Today, notification rules and spoken briefing history unchanged.

## Connect the phone

See the [Jetson companion guide](https://github.com/rhenretta/joan.jetson/blob/master/docs/MOBILE.md) for home readouts, connection checks and automatic firewall updates. The [For You guide](https://github.com/rhenretta/joan.jetson/blob/master/docs/MOBILE_RECOMMENDATIONS.md) explains how Joan identifies interests and ranks articles.

1. Connect the Android phone and the Jetson to the internet. The app accepts only `wss://joan.ciclops.io:443/mobile`. AWS relays the connection to Joan on the Jetson. The app checks the Jetson certificate against the pairing invitation and rejects redirects.
2. On the Jetson display, choose **Settings → Devices → Add device → Android phone**. For Joan’s first companion, tap **Android phone** directly under **Devices**. The QR code expires in five minutes.
3. On the new phone, open **Today → Pair with Joan → Scan QR code**. Scan the Jetson screen. You can also choose **Open file or image** or paste the entire invitation. Check that the phone shows `joan.ciclops.io`, then tap **Pair**. The phone shows six digits.
4. The Jetson opens a keypad automatically. Check the phone’s name and enter those six digits on the Jetson. During first setup only, you can make this phone an administrator or the primary phone for home readouts and website approvals. Both options start off. Tap **Pair** on the Jetson.
5. Choose **Allow notification access** and **Allow alerts**. In **Settings**, turn on **Review notifications**. Check that Android allows the important alerts, silent alerts and summary channels. Without a pairing or permission to post replacements, eligible notifications stay in the Android shade.
6. Check for **Connected**. Try typing a follow-up to an ordinary question you asked at home. Repeat on cellular with Wi-Fi off.

Anyone with access to the Jetson display and a new phone can pair it and read Joan’s shared Chat history. Additional phones join without administrator or primary phone privileges. Changing roles or removing devices requires owner verification. You can also issue and approve an invitation on a designated administrator device.

You can also start pairing from a private terminal. Scan the QR code and enter the six digits in that same terminal. Include `--readouts` only if you want to make this the primary phone. Searching text history takes a separate switch on the phone.

```sh
ssh -t joan-jetson 'cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing pair --readouts'
```

Android protects the pairing credentials with Keystore-backed encrypted preferences. If an earlier installation shows a different server address or the Jetson certificate changed, select **Settings** → **Unpair this phone**, then use a fresh pairing invitation. If a phone is lost, revoke it on the Jetson. Use the device ID returned by the first command.

```sh
ssh joan-jetson 'cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing list'
ssh joan-jetson 'cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing revoke DEVICE'
```

**Unpair this phone** removes its local credentials. Revocation at the Jetson also denies access with previously issued credentials.

For a debug build on a trusted development Mac, `python3 scripts/pair_joan.py --readouts` can deliver the one-time invitation directly over an authorized ADB connection. Keep the phone unlocked and type the digits shown by the app into the terminal. Only the invitation enters the app's private no-backup directory. The phone deletes it before pairing and receives its credentials directly from Joan. Use `ANDROID_SERIAL` to select a device and `ADB_SERVER_PORT` for a nonstandard local ADB server.

## Devices

Open **Settings → Connection → Devices**. This phone shows its own connection, roles, installed version, update state and work. Administrators can manage the other devices. You can designate an administrator during first setup or from a private owner session on the Jetson. A software upgrade keeps your current pairing and grants no new administrator role.

Joan uses the device name in Android settings, falling back to the model or “Android phone.” After an update, reconnecting refreshes the old “Pixel” default. Joan keeps other existing names. Choose **Rename in Joan** on this phone to set a nickname visible to administrators, or **Use Android name** to follow Android settings again. Both options leave your Android settings alone. Two phones can have the same name. Check the ID and the separate **This phone** and **Primary phone** labels before granting access.

To start from the Jetson display, follow [Connect the phone](#connect-the-phone). To manage devices from an administrator phone, use these steps.

1. On the administrator phone choose **Add device**, select Android or Mac and confirm with your fingerprint or device credential. The new device must already have compatible Joan software. The invitation expires after five minutes and works once.
2. Scan the QR code on the new phone or use **Show invitation text** to enter the complete invitation on the prepared device. Keep the invitation private. Confirm the name and enter the six digits shown on the joining device into the administrator screen. Authenticate again.
3. Grant administrator rights and select the primary phone separately. Verify Android permissions and website conversation links on the replacement phone. A phone that loses the primary role clears pending website actions, old links, personal texting permissions and its wake registration. It keeps send receipts to prevent duplicates. Authorize recipients again on the new primary phone.
4. Use **Remove device** to revoke access. A pending removal remains unconfirmed until the Jetson reports that access was revoked. Check **Cleanup pending** or **Cleanup confirmed** separately. A lost device might never reconnect. The Jetson is protected. Signing out locally leaves the Jetson’s record in place.

When an authenticated removal notice matches the current phone pairing, Joan clears that pairing, private local history, screened notification copies, phone rules, pending website decisions, queued work and cached reply actions. Source messages, other apps, Android permissions and shared history on the Jetson remain intact. Only a restricted cleanup receipt survives until the Jetson acknowledges it. A receipt for a former pairing cannot affect a replacement pairing.

### Screenshots

You can take screenshots of ordinary chat, settings, device lists, website requests and voice sessions. Joan blocks capture while Private Mode, a pairing code, an invitation, an approval, a message preview, a private transcript or a locked voice session is visible. Close the sensitive view to resume capture. Android’s recent apps screen hides Joan’s preview separately.

### Android app updates

Joan checks for signed releases on reconnect and periodically while running. **Devices → Check for updates** also checks immediately. Joan verifies the release against the bundled public key, then checks the downloaded file, app identity, version and signing certificates. Downloads can resume. Installation waits for idle phone and Jetson checks. Android may require permission to install from Joan or a system confirmation. Open the update alert or return to **Devices** to review it. See [Android’s installer requirements](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction(int)).

After installation, the running version must reconnect to the Jetson to confirm success. An interrupted or failed install shows a status to review before retrying. Joan does not downgrade the app automatically. A device that cannot use the installer can still receive a compatible in-place update through the development Mac.

Version 2.9.1 compresses code and native libraries in the same APK while retaining support for both processor architectures. The first update uses the old downloader. Later updates can fetch three chunks at once, write them in order and resume at the last saved byte. If installation fails, an explicit retry can reuse the downloaded file after verifying it again.

### Moving Phone rules

For an owner-requested, one-time copy, keep both phones paired and update both to Joan 2.9.1 or later. Once the Jetson has queued the copy, open Joan on the unlocked primary phone, then on the destination, outside Private Mode. Allow at least ten seconds on each. Check **Settings → Phone rules** and enable notification review separately if needed.

Joan copies active screening rules, keeps existing rules first and skips duplicates and conflicting scoped rules. The phones keep separate notification histories, roles, website permissions and texting permissions. The Jetson holds the rule text in memory only. If it restarts before delivery, open Joan on the primary phone again. The request expires after seven days.

## Website requests

This starts off. Use the phone paired for home readouts. Allow Android notification access, alerts and **Settings → Optional access → Contacts**. Turn on **Settings → Conversation → Website requests**. **Texts** adds available SMS history from the default messaging app. **Send SMS** allows a completion update to the linked contact’s verified number if the original app definitely could not submit it. Standard messaging rates may apply. If Android cannot grant it or no default SMS subscription is available, Joan alerts you instead.

1. Leave a direct conversation notification open. Tell Joan who can request website changes and which site they use. A unique contact and matching phone number can identify a conversation in the default messaging app. A display name alone cannot.
2. If Joan cannot verify the link, use **Link a conversation or review approvals → Find conversations**. For two minutes direct message alerts stay in the original apps. Choose the exact app and message, select the person’s number from Contacts, authenticate on the phone and repeat your request to Joan. A contact can have one linked conversation for several sites. To change apps, pause those assignments with Joan and forget the inactive link.
3. Joan introduces herself as **🤖 Joan** and asks for permission in the conversation. Tap her review notification to inspect what would be authorized. **Reply here** sends your words to the linked conversation. If you replied in the original app, choose **I already replied** to confirm your decision without repeating that message. Choose **Approve**, **Decline** or **Revise** and authenticate with biometrics or your device credential. Give the correction when revising. Use the same steps for sensitive deployments. A message from the requester cannot approve a change.
4. Review pending decisions in Settings if you missed a notification. If submission was uncertain, check the original conversation and confirm your reply there using **I already replied**. Android accepting a reply does not confirm delivery. No permission question, approval or uncertain send can fall back to SMS.

Linked alerts stay in the original app. The phone forwards available message text and times from approved conversations to the paired Jetson for website classification and memory. On activation it can send up to 120 likely website-related excerpts from saved notifications, visible messages and permitted SMS. Google Messages RCS and other apps depend on readable Android direct message notifications, stable conversation identifiers and a live, unique reply action. Dismissed alerts, hidden content, attachments, group conversations and missing notifications limit what Joan can read or send. There is no full RCS archive access.

Turning **Website requests** off clears local links, pending messages and decisions. The phone sends a pause request immediately or on reconnect. Keep it paired and connected until the pause reaches Joan. This leaves previously recorded Jetson history in place.

### Using both features together

Android 2.6.5 includes **Home text history** and **Website requests** in one app. Each has its own permission. During conversation discovery, setup, pending decisions and active assignments, Joan leaves the original notification available for replies. An inactive link by itself no longer prevents normal screening.

When both features are on, the phone also saves eligible incoming Google Messages previews from those protected alerts for home readouts, summaries and photo questions. These entries stay in a separate encrypted cache on the phone with a limit of 256 entries and a shared character budget. They do not create duplicate alerts or store photos, attachment links or reply actions. Turning off **Home text history** or changing the phone pairing clears this cache. Turning off **Website requests** alone preserves existing text history.

Ask “What did Maya text me about the website?” to search messages at home. Say “When Maya texts me about her bakery, handle her website changes” to start an assignment. Asking about messages cannot approve a change.

## How screening works

The connection indicator follows the live link to Joan. A slow review affects only that notification. The phone allows up to 14 seconds including preparation and transit for Joan’s 12-second review window. **Recent decisions** distinguishes a timeout from an interrupted review or a notification recovered after a restart.

In **Settings**, use **Phone rules** to change future screening and **Recent decisions** to inspect Joan’s choices. Under **Optional access**, choose which signals to share with the app from Contacts, Texts, Call history and Calendar. **Conversation detection** opens Android’s Accessibility settings.

Android can start the original sound before a listener receives the notification. Joan leaves quiet items, calls, alarms, ongoing services and unreadable content alone. For an eligible item, the phone saves it before requesting cancellation and keeps the source app's temporary open and reply actions.

Expand an alert in the notification shade to see the original text and any picture Android made available to Joan. For example, a Ring snapshot can arrive after the doorbell alert. Joan updates that alert silently. Tap it to open the source app, or use the available action buttons. Joan keeps notification pictures in a limited memory cache on the phone and excludes them from screening requests and History. If the picture is unavailable, the alert still shows the text.

For screening, the phone sends the current notification, relevant rules and limited signals such as a starred contact or recent interaction. It keeps raw contact notes, SMS history, call records, calendar titles, screen transcripts and old chat history out of screening requests. Joan can use her configured model provider. Provider processing is separate from the history Joan saves.

- **Alerts** include direct messages by default, unless they are spam or a matching rule holds them. Android's Do Not Disturb settings apply. Opening a conversation can clear its matching messages when conversation detection is enabled.
- **Held** collects routine updates quietly. Expand a notification to see the full message, the reason, and correction options. Clearing the digest affects the versions you reviewed.
- **Spam** keeps blocked items available to search, rescue or delete. Moving one item and setting a rule for future items are separate actions.
- **Phone rules** and Undo work offline. For an exact rule use wording such as `Hold messages from 'Maya' in 'Chat' containing 'order'.` The phone checks all these conditions locally. If Joan misses the screening deadline and no unambiguous exact rule matches, messages alert and other eligible items appear in Held as unreviewed.
- **Sender alerts** can span messaging apps. Ask in Chat, “Alert me when Alex or Taylor messages me in any app.” Check the names and confirm on the phone. Review the rule under **Today → Rules**. The phone matches exact display names locally, including group authors when available. Two people with the same display name both match. More specific app or thread rules still apply. A relationship saved in conversation alone doesn’t create a phone rule.
- **Replies to screened notifications** require confirmation of the recipient and message. A successful handoff to the source app does not confirm delivery. If the Android action has expired, open the source app. If a conversation request is interrupted, check Chat and the affected device before repeating it.

With home readouts enabled, each new home conversation needs a match to the enrolled speaker. A recording of the owner could pass that check. Android returns up to 20 unseen items on demand and excludes spam. The Jetson may report the phone unavailable during deep sleep or an outage. It does not schedule a readout for later.

## Sending personal texts

Try “Hey Joan, tell Alex I’ll be there in 20 minutes.” You can use your own words. For the Galaxy texting fix, use **Joan 2.9.6 or later** on your phone and **2.0.25 or later** on the Jetson.

**Joan no longer checks who is speaking for outgoing personal texts.** The paired Jetson handles this change for new and existing Android clients. Anyone heard by Joan at home or on the unlocked primary phone could request a text, approve a sensitive message or grant or revoke lasting permission to text someone. Anyone using unlocked Chat can send routine texts to approved contacts.

Check **Settings → Connection → Devices** for **Primary phone**. On that phone, allow **Contacts** and **Send SMS** under **Settings → Optional access**. Set a working default SMS line in Android. Carrier charges may apply. **Home text history** and **Website requests** have separate permissions. Neither gives Joan permission to send personal texts.

1. Ask Joan by voice to text someone. If two contacts match, tell her which person you mean. Confirm the name and last digits of the number before granting permission. Say whether you also want to send the pending message. You can revoke a person's permission by voice. Replacing the pairing clears these permissions.
2. For routine texts to approved people, ask Joan at home, speak to your unlocked primary phone or type directly in **Chat**. The home speaker can relay a text while the primary phone is locked. Private Mode pauses personal texting.
3. Changes to recipient permissions and sensitive messages need explicit spoken approval. Joan can ask to grant permission and send a routine message together. She asks separately about sending a sensitive message. If Joan asks while you’re in Chat, tap the regular microphone to answer. A clear “yes” answers the current question once.
4. Answer a pending question within 45 seconds. The phone session lasts up to two minutes. Muting, changing microphones, locking the phone, leaving the conversation, disconnecting or entering Private Mode ends the phone session. If a prompt expires, make a new request.

Every message Joan sends includes **🤖 Joan**. A reply can use a live, verified Android notification action, including Google Messages. Android accepting a reply does not prove delivery or RCS use. New texts and replies with no available action use SMS, which may have different privacy protections. If the result is uncertain, check the conversation before trying again. Joan does not switch to SMS after a possible submission or to bypass an app's unlock requirement.

For personal texts by voice, Joan checks pronunciations on the phone. A unique match needs no spelling confirmation. Multiple contacts or lines with the same spoken name require clarification. Typed requests, phone numbers and saved contact references retain their original matching rules.

The offline index is generated by [build_spoken_names.py](scripts/build_spoken_names.py) from CMUdict 1.1.1. It groups spellings with identical sets of American English pronunciations, including stress. Words outside the dictionary match literally. The [CMUdict notice](app/src/main/resources/joan/cmudict-license.txt) ships with the index.

### When your phone is asleep

Ask the Jetson directly. Starting in Joan 2.9.4, a configured Jetson can wake the primary phone over Firebase Cloud Messaging. If Android allows notifications, **Connecting to Joan** appears for up to 30 seconds. You can leave the phone locked without tapping anything. Joan waits up to 135 seconds for the phone to reconnect on an opening request. If that wait expires, there’s no queued message to send later.

Wake signals require Google Play services, internet access and a [wake-enabled build](#build-and-upgrade). The authenticated primary phone registers a token, a random pairing reference and readiness flags with the Jetson. A wake signal carries the reference, an operation name, a one-time value and an expiry. No recipient, message or pairing credentials go through Firebase. The phone rejects mismatched, expired or repeated signals. Reconnecting cannot approve or replay a request.

### Did my text go through?

| What you hear | What to do |
| --- | --- |
| Joan is waiting for your phone | Give it time to reconnect. A connection notification only means the phone is trying. |
| Nothing was sent | Check the reason Joan gave. For SMS, check the primary phone’s permission, default line and cellular service before making a fresh request. |
| Submitted | Joan handed the request to Android or the messaging app. Give it time and check the conversation before asking again. |
| Sent | Android confirmed sending every SMS part. Delivery can still be pending. |
| Delivered | Every SMS part has a delivery report. This does not tell you whether the recipient read it. |
| Partial or uncertain | Check the conversation first. Repeating the request can duplicate some or all of the text. Joan won’t retry automatically. |

Joan briefly checks the same personal SMS attempt for send confirmations. A later receipt can update the phone’s record after Joan answers.

**Galaxy fix in 2.9.6.** The 🤖 signature makes even an English message use Unicode. Some phones deny a carrier lookup when Android splits a long text. Joan now splits it locally if the built-in splitter fails or changes the wording. She keeps whole characters together and submits all parts in one call. The fix needs no additional phone permission.

The [Jetson troubleshooting guide](https://github.com/rhenretta/joan.jetson/blob/master/docs/MOBILE.md#check-texting-without-sending-a-message) explains how to test wake, contact access and SMS preparation without texting anyone.

## Home text history

To ask the home speaker about earlier texts, use a phone paired for readouts and enroll your voice on the Jetson. On the phone, open **Settings → Optional access** and allow **Texts** for SMS and MMS, and **Contacts** for names. Turn on **Home text history** in **Settings → Conversation**. It starts off, including after an upgrade from a version without this switch. Unpairing or replacing the pairing clears this permission.

Tap **Check access** to test the phone’s local sources. The check shows availability only. It sends nothing to Joan or OpenAI. “Saved notifications available” means the local database is accessible. It cannot verify that every app posts a readable notification.

Ask the home speaker “How many texts did I get today?” or “Read my texts from Maya yesterday.” When Joan asks you to confirm a contact or keep reading, you can say “Yes.” Joan checks that you’re still speaking. Similar voices and recordings can fool this check. A new conversation requires a fresh voice match. The phone searches received SMS, text parts of received MMS and eligible saved message notifications. A recent search covers seven calendar days on the phone. RCS coverage depends on what the phone makes available. Searches leave read status unchanged.

You can ask “What have Maya and I been talking about today?” or “When did we agree to meet?” For a conversation with one confirmed contact, Joan can also include sent SMS and the text of direct sent MMS. An inbox summary such as “Give me the gist of those messages” covers received messages only. To answer questions, the phone sends the paired Jetson up to 30 matching excerpts of up to 500 characters each. OpenAI processes the excerpts to produce the answer. Saved notifications can supply incoming messages, but may be incomplete and do not supply your side of an RCS chat.

When relevant to your question about a conversation with one person, Joan can send OpenAI one photo with nearby texts. For example, a picture might explain what you and Maya discussed today. The phone first marks which messages have photos without opening the images. Joan checks your sharing rules and can request one specific attachment. The phone rechecks the contact and message before creating a smaller JPEG in memory without copying the original file metadata. If the selected photo is unavailable, Joan won’t substitute a different one. Counts and ordinary readouts send no photos. Older home speakers can still request on-device labels and detected text for up to two matching images.

Direct MMS photos are available with text access. A photo in Google Messages also needs a matching active notification and permission to read its attachment. Expired notification grants, images from group conversations and other attachments are excluded. The app does not save copies of images or attachment links.

To recognize a renamed contact when checking photo rules, the phone sends the paired Jetson opaque identifiers for the matched contact and each normalized phone number. The identifiers use a random key stored privately on this phone. They let Joan match a restriction when the contact or any one number stays the same. They survive app updates and permission changes. Clearing app data or reinstalling the app changes the key.

You can give Joan a first name, surname, saved nickname or part of a name. When Joan has a family clue from her memory, she can check contacts without fetching messages and ask you to confirm. For an uncertain match the phone may return up to three candidate names with contact references. Choose by name or say “the second one.” For identical names, Joan may ask for the last four digits. The phone checks the digits locally.

For a readout the phone sends matching names, times and up to three excerpts at a time to the paired Jetson. OpenAI processes spoken excerpts for speech. A count request returns no message bodies. Joan remembers confirmed family names and relationships in her graph. She keeps phone-specific contact references separately and the phone rechecks them on later searches.

Home lookups work while the phone is locked and independently of Private Mode. Turn off **Home text history** to revoke these lookups. If connected, the phone also asks the home speaker to stop any pending text readout. This cannot recall excerpts already sent. Ordinary unseen notification readouts remain separate.

Joan reconnects when the phone switches networks or Android restores network access. The home speaker can check whether the app is responding and whether **Home text history** is on without opening your messages or contacts. During a lookup the app can keep the processor awake for up to five seconds, or eight seconds for photo questions, with the screen off. An interrupted request needs a fresh question.

## Voice and privacy

**Settings → Conversation → Optional voice practice** compares voice checks on the Jetson. Use imaginary details and wait for **Listening** each time. The paired Jetson processes samples in memory. Practice has no effect on personal texting and cannot look up contacts, send texts or change permissions.

Start a voice session with the microphone, widget or **Talk** action. Speak and pause for an answer. The phone allows 0.7 seconds of quiet after a brief reply and 1.6 seconds after longer speech. Practice and live speech use the same timing. The phone sends up to about 24 seconds of speech. Speak again to interrupt playback, or use Mute or Stop.

For hands-free use, open **Settings** on the paired phone and enable **Listen for “Hey Joan”**. Allow microphone access and notifications. The phone checks the phrase locally with openWakeWord and an exact Vosk phrase check. The two-second wake buffer stays in memory on the phone. Say “Hey Joan,” wait for a short vibration, then speak your request. If Joan asks a texting question on an unlocked phone, the notification shows when you can answer without repeating the wake phrase. Begin speaking within 15 seconds. Otherwise Joan returns to listening for the phrase after answering. Tap **Stop** on the ongoing notification to turn listening off. Re-enable it after restarting the phone.

On the locked phone, Joan answers general questions only. Unlock for private details, device actions or any voice request in Private Mode. Locking the phone ends a voice session started while unlocked.

Enable **Private Mode** in Settings before starting a private conversation. Private turns use temporary context, stay out of shared Chat, and clear on exit. Private Mode does not erase notification records or control the model provider's retention policy.

## Build and upgrade

Use JDK 17, Android SDK 35, Build Tools 34.0.0 and Python 3. The app supports Android 13 and later.

For the wake-enabled build, place the Firebase Android configuration for `com.personal.pixelagent` in `app/google-services.json` from the same project as the Jetson sender. This file stays outside Git. Keep sender credentials on the Jetson. Builds without this file support automatic WebSocket reconnection but cannot register for a wake signal. Verify `:app:processDebugGoogleServices` runs and the APK retains the existing signing certificate before publishing a wake-enabled update.

On a fresh checkout, sync the wake models **before building**. Run the following commands from the Android repository root. The sync script needs `rsync`, `shasum` and a working `joan-jetson` SSH alias. It copies the three ONNX files and the Vosk English model from `~/joan.jetson/models` on the Jetson into `app/src/main/assets/wake/` and verifies their checksums. These assets stay out of Git and ship in the APK.

```sh
./scripts/sync_wake_models.sh
./gradlew testDebugUnitTest assembleDebug
python3 scripts/check_native_pages.py app/build/outputs/apk/debug/app-debug.apk
```

The APK packages arm64 and x86-64 libraries. The deployment script checks the ZIP entry offsets, ELF LOAD alignment and GNU_RELRO boundaries against [Android's 16 KB page requirements](https://developer.android.com/guide/practices/page-sizes). On Android versions reporting it, verify `pageSizeCompat=0` in `adb shell dumpsys package com.personal.pixelagent` after an in-place update.

Use an authorized Android phone over ADB. If multiple phones are connected, set `ANDROID_SERIAL` to the intended device. Test the upgrade on a copy before replacing live screening. Keep the original signing key and any existing backups. The preflight saves the installed base APK under `app/build/previous-joan.*` and checks the signing certificate and version. This APK contains no user data. Keep a separate copy outside the build directory for rollback.

```sh
./scripts/deploy_and_grant_pixel.sh --check
./scripts/deploy_and_grant_pixel.sh
```

The installer updates in place without clearing data. Run with `--grant` only when you intend to enable the optional Android context permissions, microphone, notification access and accessibility observer via ADB. A certificate mismatch or attempted downgrade stops the install. Keep the existing installation intact if a check fails. For rollback, rebuild the previous source with the matching key and a compatible version code, then verify the local database and grants before resuming screening.

The unit tests exercise simulated requests and Android policies. Verify the signed upgrade, permissions, notification sound and read state, local recovery, actual Wi-Fi and cellular latency, voice routes, locked wake, battery use, private sessions, revocation and readouts on the devices before relying on them.
