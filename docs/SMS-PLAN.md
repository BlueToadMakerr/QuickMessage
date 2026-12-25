# Phone texting (SMS / MMS / RCS) and calls: the plan

**Status (build 1214): steps 1 to 4 are built** (SMS and MMS on the phone, encrypted sync, sending from other devices, emoji reactions). Calls (step 5) and RCS are not. The Android parts are untested on a real phone. This records what is possible, what is not, and how it works.

## What Android allows

| Thing | Possible? | How |
|---|---|---|
| Send / receive **SMS** | Yes | `SmsManager` to send, a `BroadcastReceiver` for `SMS_RECEIVED` to receive. Needs the SMS permissions; reading the inbox needs QuickMessage to be the **default SMS app** (or read-only `READ_SMS`). |
| Send / receive **MMS** | Yes, harder | Only the default SMS app may receive MMS (`WAP_PUSH_DELIVER`). Sending uses `SmsManager.sendMultimediaMessage`. |
| **RCS** | **No public API** | Google's RCS (Google Messages) and carriers' RCS are not open to other apps. A third-party app can't send or receive RCS. Chats with RCS-only features (typing, read receipts, high-res media) stay in Google Messages. |
| Calls with the phone's number | Partly | An app can answer / place calls through `InCallService` / `ConnectionService` only as the default dialer. QuickMessage can instead **relay**: the phone (online) places or answers the call and QuickMessage carries the audio to the other device. This is a large separate project. |
| iPhone | **No** | iOS has no API to read or send SMS/iMessage for other apps. iOS can only show QuickMessage chats, not phone texts. |

## How "send from another device" would work

The Android phone is the **gateway**: it holds the SIM.

1. The phone app (as default SMS app) mirrors each text into the database under the user's own account, e.g. `sms/{uid}/{numberId}/threads/{thread}/messages/{key}`, and writes `sms/{uid}/{numberId}/gateway = {online, lastSeen}` every minute.
2. A second device (web, tablet, another phone) shows those threads. Sending writes an **outbox** entry `sms/{uid}/{numberId}/outbox/{key}`.
3. The gateway phone sees the outbox entry (the live connection it already keeps for notifications), sends it with `SmsManager`, and writes the result back (sent / delivered / failed).
4. If `lastSeen` is older than ~3 minutes the thread shows "Phone offline: texts will send when it is back".

Numbers can be synced to more than one QuickMessage account of the same person by the user adding each number to their account (verified with a code sent to that number).

## Privacy and rules to decide first

- Text content is stored in the user's database account: encrypt it with the same per-user key idea as encrypted chats (the user's other devices need the key), and tell the user that carrier texts are not end-to-end encrypted on the way to the other person.
- Rules: only the owner reads / writes `sms/{uid}`; the outbox accepts only text up to 1600 characters or a media reference, rate limited.
- Becoming the default SMS app means QuickMessage must handle every text, notifications, spam and blocking. Google Play restricts SMS permissions: the app can only be listed with a "default SMS handler" declaration. Sideloaded APKs are fine.

## Build order

1. Android default-SMS-app role, receive and send SMS, a basic thread list on the phone only.
2. Mirror to the database, gateway heartbeat, outbox, and the web thread view with the "phone offline" indicator.
3. Several numbers (dual SIM) and adding a number on another account.
4. MMS pictures.
5. Calls through the phone (relay).


## What is built (build 1214)

- **Android:** QuickMessage can be the default messaging app (`Sms.kt`, `SmsReceivers.kt`, `SmsComposeActivity.kt`, `MmsPdu.kt`, `MmsFileProvider.kt`, bridge `SmsBridge.kt`). It receives and sends SMS, receives and sends MMS (pictures, video, audio, group), keeps everything in the phone's own message store, and notifies. The bridge hands out a secret only while the texts page (`sms.html`) is on screen, so plugins and other pages cannot read texts.
- **Page:** `sms.html` / `js/sms.js`: conversations, messages, pictures, sending, attachments, settings.
- **Encrypted sync, opt-in only:** nothing leaves the phone until the person types "sync" in the consent box. Texts are encrypted on the phone with a personal "vault" key (`crypto.js`, wrapped for the user's own identity key and stored at `vaults/{uid}`). The database (`sms/{uid}/…`, owner-only rules) holds encrypted blobs plus times and sizes. Phone numbers never appear in paths: thread and line ids are keyed hashes.
- **Sending from another device:** a second, separate opt-in ("Allow other devices to send"). The other device writes an encrypted request to `outbox`; the phone (gateway, `js/sms-sync.js`) sends it, deletes the request and writes an ack. The gateway heartbeat (`gw`) drives the "Your phone is offline" line. The gateway runs while the app is running (the app keeps itself alive for notifications).
- **Reactions:** `js/sms-react.js` reads iPhone tapbacks (`Loved “…”`, `Removed a heart from “…”`) and emoji reactions (`Reacted 😀 to “…”`) from received texts and shows them on the right message; reactions you pick are sent in the same wording, so an iPhone shows a real tapback. A reaction text it can't match to a message stays visible as a normal text.

## Limits to know

- MMS needs mobile data. Carriers refuse large files (the page shrinks pictures; videos over 1 MB are refused). MMS parsing and sending is a compact own implementation, not a full MMS library.
- Sync copies go under the phone's first SIM line; both SIMs' texts are copied, but the line choice for sending uses the SIM picker only on the phone.
- The cloud copy can only be read with the account's identity key (recovery code on a new device).
- Messages you delete on the phone are not removed from the copy automatically.


## Companion mode (build 1215)

QuickMessage works without being the default SMS app, like AirDroid: READ_SMS to list texts, SMS_RECEIVED to notice new ones, SmsManager to send plain texts. Sent texts and read marks live in QuickMessage's private storage (`sms_local`), because only the default app can write the phone's store. MMS / group sending, deleting and RCS are not available in this mode (RCS is never available to third-party apps). Choosing QuickMessage as the default app stays optional.
