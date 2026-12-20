# Phone texting (SMS / MMS / RCS) and calls: the plan

Not built yet. This records what is possible, what is not, and the order to build it in.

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
