# Tool Reference

Every tool droid-mcp ships, one section per module: what the module needs, then its tools. [Resources and prompts](#resources-and-prompts) are at the end. The exact types, ranges and result keys are in the generated [`tool-contract.txt`](../droid-mcp-all/api/tool-contract.txt).

**Parameters** are optional unless marked (required). Ranges are inclusive: `limit` (1-100, default 10). Choices are separated by slashes: `box` (`inbox`/`sent`). A dash means no parameters.

**Results.** Every tool declares an `outputSchema`, and a successful call returns `structuredContent`. Image tools (`view_media`, `view_pdf`, `take_photo` with `return_data`, `take_screenshot_via_a11y`, `capture_screen_quiet`, `generate_qr_code`) send the image as an MCP `image` block instead of base64 in the JSON; in-process callers still get the base64 in `ToolResult.data`.

> [!IMPORTANT]
> On Android 10+, tools that open another app or screen (`launch_app`, `create_alarm`, `create_timer`, `toggle_wifi`, `set_brightness`, `send_intent`, `share_content`, `open_deep_link`) fail while the host app is in the background, unless it can display over other apps.

## Special access

Most permissions are runtime permissions your app requests. These are granted in system Settings instead:

| Module | Needs | Granted in |
|--------|-------|-----------|
| `playback`, `notifications-reply`, `notification-watch` | Notification access; your service extends `McpNotificationListenerServiceBase` | Settings › Notification access |
| `accessibility` | Your service extends `DroidMcpAccessibilityService` | Settings › Accessibility |
| `ime` | Your service extends `DroidMcpInputMethodService`, enabled and selected | Settings › Keyboard |
| `overlay` | Display over other apps | Settings › Special access |
| `screenshot` | Screen-capture consent, held by `DroidMcpCaptureService` | Consent dialog |
| `dnd` | Do Not Disturb access (`set_dnd_mode`) | Settings › Special access |
| `settings`, `ringtone` | Modify system settings (`set_brightness`, `set_ringtone`) | Settings › Special access |
| `network`, `apps` | Usage access (`get_data_usage`, `get_app_usage`) | Settings › Special access |
| `files`, `downloads` | "All files" access, to see other apps' documents (optional, Android 11+) | Settings › Special access |
| `health-connect` | Access to each kind of health data, Android 14+ | Health Connect's permission screen |
| `shizuku`, `root` | Shizuku running, or a rooted device | [SHELL.md](SHELL.md) |

The host app's [manifest](../app/src/main/AndroidManifest.xml) declares each of these services, with the XML configs they need.

## Contents

| Area | Modules |
|------|---------|
| Personal data | [Calendar](#calendar), [Contacts](#contacts), [SMS](#sms), [Call Log](#call-log), [Files](#files), [Media](#media), [Downloads](#downloads), [Share](#share), [Clipboard](#clipboard), [Notifications](#notifications), [Ask](#ask) |
| Device state | [Device](#device), [Screen](#screen), [Keyguard](#keyguard), [Telephony](#telephony), [Network](#network), [WiFi](#wifi), [Bluetooth](#bluetooth), [Audio](#audio), [USB](#usb), [NFC](#nfc), [Biometric](#biometric) |
| Sensors and location | [Location](#location), [Sensors](#sensors), [Health](#health), [Health Connect](#health-connect) (opt-in) |
| Device actions | [Apps](#apps), [Alarms](#alarms), [Settings](#settings), [Do Not Disturb](#do-not-disturb), [Flashlight](#flashlight), [Vibration](#vibration), [Wallpaper](#wallpaper), [Ringtone](#ringtone), [Text-to-Speech](#text-to-speech), [Print](#print), [Intent and Share](#intent-and-share) |
| Camera and vision | [Camera](#camera), [Screenshot](#screenshot), [QR and Barcode](#qr-and-barcode), [ML Kit](#ml-kit) |
| Web | [Web](#web) |
| Other apps and UI | [Playback](#playback), [Notification Reply](#notification-reply), [Notification Watch](#notification-watch), [Accessibility](#accessibility), [IME](#ime), [Overlay](#overlay) |
| Power tools (opt-in) | [Shell: Shizuku or root](#shell-shizuku-or-root) |
| Beyond tools | [Special access](#special-access), [Resources and prompts](#resources-and-prompts) |

---

## Calendar

**Needs:** `READ_CALENDAR`. `create_event`, `update_event` and `delete_event` are registered only when `WRITE_CALENDAR` is also granted.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `read_calendar` | Events in a date range, including occurrences of recurring events and multi-day events | `start_date` (required, YYYY-MM-DD)<br>`end_date` (YYYY-MM-DD, default `start_date`)<br>`limit` (1-100, default 10) |
| `find_free_time` | Gaps between events within the same hours of each day, plus all-day events, which don't count as busy | `start_date` (YYYY-MM-DD, default today)<br>`end_date` (default `start_date`, at most 31 days in all)<br>`duration_minutes` (5-1440, default 30)<br>`day_start` (HH:mm, default 09:00)<br>`day_end` (HH:mm or 24:00, default 17:00)<br>`skip_weekends` (default false)<br>`limit` (1-100, default 20) |
| `search_events` | Events whose title or description contains a keyword. A recurring event is returned once, not per occurrence. | `query` (required)<br>`limit` (1-100, default 10) |
| `list_calendars` | Calendars on the device: id, name, account, color, whether events can be added, and which one `create_event` uses by default | `writable_only` (default false) |
| `create_event` | Create an event, once or repeating | `title` (required)<br>`start` (required, YYYY-MM-DD HH:mm, or YYYY-MM-DD for all-day)<br>`end` (required, same format; exclusive for all-day)<br>`location`<br>`description`<br>`calendar_id` (integer from `list_calendars`, default: primary writable calendar)<br>`all_day` (default false)<br>`repeat` (`daily`/`weekly`/`monthly`/`yearly`)<br>`repeat_interval` (1-99, default 1)<br>`repeat_days` (with `weekly`, e.g. `mon,wed`)<br>`repeat_until` (YYYY-MM-DD, inclusive) or `repeat_count` (1-999)<br>`reminder_minutes` (0-40320) |
| `update_event` | Change an event, or one occurrence of a recurring event with `occurrence_start`. Only the fields passed are written. | `event_id` (required, ≥ 1)<br>`title`<br>`description`<br>`location`<br>`start` (YYYY-MM-DD HH:mm, or YYYY-MM-DD for all-day)<br>`end` (same format; exclusive for all-day)<br>`all_day` (changing it needs both `start` and `end`)<br>`occurrence_start` (the `start` from `read_calendar`)<br>`repeat`, `repeat_interval`, `repeat_days`, `repeat_until`, `repeat_count` (as in `create_event`)<br>`reminder_minutes` (0-40320, or -1 to remove) |
| `delete_event` | Delete an event. For a recurring event this deletes the whole series, or one occurrence with `occurrence_start`. | `event_id` (required, ≥ 1)<br>`occurrence_start` (the `start` from `read_calendar`) |

`find_free_time` looks at the calendars shown in the calendar app and skips events marked as free, cancelled or declined. A client without `read_calendar` gets the gaps but not the all-day events.

`update_event` and `delete_event` return an error when the event doesn't exist (so a second delete reports not-found) or its calendar is read-only. When `update_event` gets only one of `start`/`end`, it checks the new value against the event's stored other end. `reminder_minutes` replaces the reminders the event has.

For a recurring event, `update_event`:

- changes one occurrence with `occurrence_start`, times included. That occurrence then has its own id, returned as `occurrence_event_id`.
- without it, changes the title, description, location and reminder of every occurrence, but not the times. To move them all from some day on, end the event with `repeat_until` and create a new one.
- replaces how it repeats with `repeat`. `repeat_until` or `repeat_count` without `repeat` only changes when it ends. Occurrences changed on their own before stay in the calendar; `changed_occurrences` lists them so they can be deleted.

Changing or deleting one occurrence works only for events synced to an account: Android can't do it in a calendar that is only on the phone, or before a new event's first sync. The tools then return an error and change nothing.

`create_event` refuses repeats that contradict each other, and `repeat_days` without the day of `start`. Without `repeat_until` or `repeat_count` an event repeats forever. `read_calendar` and `search_events` say which events are `recurring`.

## Contacts

**Needs:** `READ_CONTACTS`. `create_contact`, `update_contact` and `delete_contact` are registered only when `WRITE_CONTACTS` is also granted.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `search_contacts` | Contacts whose name, phone number, email address or company contains the query, name matches first. Numbers match in any formatting, with or without the country code. | `query` (required)<br>`limit` (1-100, default 10) |
| `read_contact` | One contact's phone numbers, emails, postal addresses, companies with job titles, birthday (`YYYY-MM-DD`, or `--MM-DD` without a year) and note | `contact_id` (required, integer) |
| `list_contacts` | Paginated contact list | `limit` (1-100, default 50)<br>`offset` (≥ 0, default 0) |
| `create_contact` | Add a contact to the local device account. Returns `contact_id` (usable with `read_contact`) and `raw_contact_id`. | `name` (required)<br>`phone`<br>`phone_type` (`mobile`/`home`/`work`/`other`, default `mobile`)<br>`email`<br>`email_type` (`home`/`work`/`other`, default `home`) |
| `update_contact` | Rename a contact, or add or remove one phone number or email. Only what is passed changes. | `contact_id` (required, ≥ 1)<br>`name`<br>`add_phone`<br>`phone_type` (default `mobile`)<br>`remove_phone`<br>`add_email`<br>`email_type` (default `home`)<br>`remove_email` |
| `delete_contact` | Delete a contact and everything merged into it | `contact_id` (required, ≥ 1) |

`remove_phone` matches by digits, ignoring formatting, and `remove_email` ignores case. Removing a number or address the contact doesn't have is an error, so a typo isn't silently ignored. `delete_contact` reports not-found on a repeated call.

## SMS

**Needs:** `READ_SMS` and `SEND_SMS`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_conversations` | Conversations, newest first: the numbers in each, whether it's a group, unread count and last message | `address`<br>`limit` (1-50, default 10) |
| `read_messages` | SMS and MMS messages, newest first, optionally from one number, conversation or date | `box` (`inbox`/`sent`/`all`, default `inbox`, or `all` with `thread_id`)<br>`address`<br>`thread_id` (from `list_conversations`)<br>`since` (YYYY-MM-DD)<br>`limit` (1-100, default 10) |
| `search_messages` | SMS and MMS messages whose text contains a keyword | `query` (required)<br>`limit` (1-100, default 10) |
| `send_message` | Send an SMS and wait up to 15 s for the radio to confirm each part | `to` (required, phone number)<br>`body` (required) |
| `get_message_attachment` | A picture from an MMS as an image content block, or the text of a contact card or note. Videos and sound aren't supported. | `attachment_id` (required, from a message's `attachments`) |
| `send_mms` | Send a picture, video, sound or contact card, or one message to a group, and wait up to 50 s for the carrier. Pictures are scaled down to the carrier's limit and sent as JPEG without their metadata, location included; a GIF that fits goes as it is. | `to` (required, array of phone numbers; more than one makes a group)<br>`body`<br>`attachment_path`<br>`subject`<br>(`body` or `attachment_path` is required) |

`send_message` rejects malformed phone numbers. A radio-reported failure is an error. If no confirmation arrives within 15 s, the call still succeeds, with `sent: false` and `status: "timeout"`: the message may still arrive, so don't resend it automatically. A confirmed send returns `sent: true` and `status: "sent"`. `send_mms` does the same with its 50 s.

`list_conversations` and `get_message_attachment` need `read_messages` to be allowed for the same client, `send_mms` needs `send_message`, and its `attachment_path` needs `read_file` (`droid-mcp-files`).

`send_mms` needs mobile data and a carrier that supports MMS. RCS chats aren't in Android's message store, so none of these tools see them. The module adds a content provider (`<applicationId>.droidmcp.mms`, not exported) that hands an outgoing MMS to Android.

## Call Log

**Needs:** `READ_CALL_LOG`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `read_call_log` | Recent calls, newest first | `limit` (1-100, default 10)<br>`offset` (≥ 0, default 0)<br>`type` (`all`/`incoming`/`outgoing`/`missed`, default `all`) |
| `search_call_log` | Calls whose number or contact name contains the query | `query` (required)<br>`limit` (1-100, default 10) |

## Files

**Needs:** `READ_EXTERNAL_STORAGE` on API 32 and below; nothing on API 33+.

The write tools (`write_file`, `create_upload_link`, `create_directory`, `move_file`, `delete_file`) are opt-in: `FilesTools.all(context, includeWriteTools = true)`. Even then they're registered only where file writes work:

- API 30+: always.
- API 28: once `WRITE_EXTERNAL_STORAGE` is granted.
- API 29: Android 10 blocks file writes to shared folders, so the host must declare `WRITE_EXTERNAL_STORAGE` up to API 29 itself (`tools:replace="android:maxSdkVersion"`), set `android:requestLegacyExternalStorage="true"`, and have the permission granted.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `browse_files` | List a directory: name, size, modified date, whether each entry is a directory | `path` (default `/sdcard`)<br>`limit` (1-100, default 10) |
| `read_file` | Read a text file. Binary files return an error; for PDFs use `view_pdf`. | `path` (required)<br>`max_lines` (1-1000, default 100) |
| `view_pdf` | One page of a PDF as an image content block, with the number of pages. What was filled into a form, signatures and comments may be missing, above all before Android 15. PDFs with a password return an error. | `path` (required)<br>`page` (≥ 1, default 1)<br>`max_dimension` (64-4096, default 1600) |
| `search_files` | Case-insensitive filename search, recursive to depth 5 and time-bounded | `query` (required)<br>`path` (default `/sdcard`)<br>`limit` (1-100, default 10) |
| `write_file` | Write UTF-8 text (up to 1M characters). Creates new files only, unless `mode` says otherwise. | `path` (required)<br>`content` (required)<br>`mode` (`create`/`overwrite`/`append`, default `create`)<br>`create_dirs` (default false) |
| `create_download_link` | A temporary URL for copying a file of any type or size to the computer, or a folder or several files as one zip, with a ready `curl` command. HTTP server only. | `path` (file or folder) or `paths` (array) |
| `create_upload_link` | A temporary URL for copying one file of any type or size from the computer to the phone. HTTP server only. | `path` (required, including the file name)<br>`overwrite` (default false)<br>`create_dirs` (default false) |
| `create_directory` | Create a directory and any missing parents. Succeeds unchanged when it already exists. | `path` (required) |
| `move_file` | Move or rename a file or directory | `source` (required)<br>`destination` (required)<br>`overwrite` (default false) |
| `delete_file` | Delete a file, or a directory with `recursive` (at most 1000 entries) | `path` (required)<br>`recursive` (default false) |

Paths are sandboxed to external storage; anything outside it is rejected.

- `view_pdf` needs `read_file` to be allowed for the same client, and the link tools need `read_file` and `write_file`. How the URLs work: [File links](PAIRING.md#file-links).
- A zip holds up to 5,000 files and 4 GB, uncompressed. It leaves out hidden files, symbolic links and everything under `Android/`, and `skipped` counts files and folders that can't be read. For a folder, `note` says when Android may be hiding other apps' documents. If one of its files changes or goes away before the download starts, the link answers 410.
- On Android 11+, other apps' non-media files are not visible, and writes work only on this app's own files and on new files in shared folders such as Download/ and Documents/. "All files" access (`MANAGE_EXTERNAL_STORAGE`) lifts both: declare it in your app and send the user to `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`. The droid-mcp app offers it under Permissions. Google Play allows it only for a few kinds of apps, so the modules don't declare it.
- The storage root, its top-level folders (DCIM, Download, …) and everything under `Android/` (other apps' data) can't be moved, deleted or replaced, and the write tools don't write under `Android/`. Plain files in the root are fine.
- `move_file` with `overwrite` sets the old destination aside and puts it back if the move fails. If a cross-volume move copies a directory but can't remove all of the original, it reports an error saying both now exist. A rename that only changes letter case works.
- Paths through a broken symbolic link are refused.
- Recursive deletes and cross-volume moves refuse trees that contain symbolic links. Deleting a link removes the link, not its target.

## Media

**Needs:** `READ_MEDIA_IMAGES` and `READ_MEDIA_VIDEO` on API 33+; `READ_EXTERNAL_STORAGE` below that.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `search_media` | Photos and videos by filename or date. Items without a capture date (screenshots, downloads) go by their modification date. | `query`<br>`start_date` (YYYY-MM-DD)<br>`end_date` (YYYY-MM-DD, inclusive)<br>`media_type` (`images`/`videos`/`all`, default `all`)<br>`limit` (1-100, default 10)<br>`offset` (≥ 0, default 0) |
| `view_media` | One photo, or one frame of a video, as an image content block: upright, scaled down, without its metadata | `media_id` (required, ≥ 1)<br>`media_type` (`image`/`video`, default `image`)<br>`at_seconds` (videos only, ≥ 0; default: a typical frame)<br>`max_dimension` (64-4096, default 1280) |
| `get_media_metadata` | Metadata for one MediaStore item | `media_id` (required, integer)<br>`media_type` (`image`/`video`, default `image`) |
| `list_albums` | Albums (MediaStore buckets) with item counts | `limit` (1-100, default 10)<br>`media_type` (`images`/`videos`/`all`, default `images`) |

## Downloads

**Needs:** `READ_EXTERNAL_STORAGE` on API 32 and below; nothing on API 33+.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_downloads` | Files in the Downloads folder | `limit` (1-100, default 10)<br>`sort_by` (`date`/`name`/`size`, default `date`) |
| `search_downloads` | Downloads whose filename contains the query (case-insensitive) | `query` (required)<br>`limit` (1-100, default 10) |

On Android 11+, other apps' non-media files are hidden without "All files" access (see [Files](#files)).

## Share

**Needs:** nothing. The user hands over each item with the Share button of another app, so files Android hides from this one (a PDF in Drive, a picture in a chat) work too.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_shared_items` | What the user shared, newest first: `id`, `kind` (`text` or `file`), name, type, size, and the start of a text | `limit` (1-100, default 20) |
| `get_shared_item` | One item: the text or link, a picture as an image (at most 1280 px a side), and for files a temporary URL with a ready `curl` command | `id` (required) |
| `delete_shared_items` | Delete items; the user's originals stay | `ids` (required, array) |

Items are copies in the app's private storage. They go after 7 days, at most 500 are kept, and 200 MB of the phone's storage is left free. Text over 50,000 characters is cut, with a URL for the whole. How the URLs work: [File links](PAIRING.md#file-links). In-process there is no URL, and files come with their `path`.

In your own app, add an exported activity for `ACTION_SEND` and `ACTION_SEND_MULTIPLE`, and keep it open while it saves:

```kotlin
lifecycleScope.launch {
    val result = ShareReceiver(applicationContext).receive(intent, confirm = { names -> askUser(names) })
    // result.saved and result.failed say what to show the user
}
```

`confirm` is asked about files the sending app may not be allowed to read itself, such as a contact; without it they are refused. Call `SharedInbox(context).deleteExpired()` about once a day, so old items go even when nobody uses the tools, and leave `files/droid-mcp-shared` out of your app's backups. The other direction, sharing from a tool, is `share_content` in [Intent and Share](#intent-and-share).

## Clipboard

**Needs:** nothing. On Android 10+, `read_clipboard` works only while the host app is in the foreground or is the default keyboard; otherwise it returns an error.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `read_clipboard` | Read the current clipboard | - |
| `write_clipboard` | Put text on the clipboard | `text` (required)<br>`label` (default `droid-mcp`) |

## Notifications

**Needs:** nothing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_active_notifications` | The host app's own active notifications | `limit` (1-100, default 10) |

This returns only notifications the host app posted, except approvals and what clients show with [Ask](#ask). To read other apps' notifications, use `list_notifications` in [Notification Reply](#notification-reply), or [Notification Watch](#notification-watch) for a live feed.

## Ask

**Needs:** `POST_NOTIFICATIONS` on Android 13+, unless your app shows the questions itself.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `ask_user` | Ask the phone's user a question. They answer from a notification, with a button or in their own words. | `question` (required, up to 1000 characters)<br>`options` (array, up to 3 of 40 characters)<br>`wait_seconds` (0-55, default 50)<br>`expires_in_minutes` (1-60, default 10) |
| `get_answer` | Wait for the answer to an earlier question | `question_id` (default: this client's newest)<br>`wait_seconds` (0-55, default 50) |
| `cancel_question` | Take back a question that no longer needs an answer | `question_id` (required) |
| `notify_user` | Show a notification that needs no answer | `title` (required, up to 100 characters)<br>`text` (up to 1000) |

- Many MCP clients give up on a call after about a minute, so `ask_user` returns `status: waiting` before that and the client goes on with `get_answer`. The other statuses are `answered`, `dismissed`, `expired`, `cancelled` and `not_shown` (your app's screen went away and notifications are off). The result repeats the question.
- A client sees only its own questions. Clients that share a token count as one. It can have 3 waiting (10 for all clients together), and ask 10 questions and send 10 messages in 5 minutes. The newest 10 messages stay on the phone, since Android drops an app's notifications past about 50. Answers are kept for an hour, in memory only: they go when the app's process ends.
- Android shows three buttons on a notification, so with three options there is no "Reply…"; other words can then be typed only in your app.
- Answering needs an unlocked phone.

To show the questions in your own app, collect `UserQuestions.shared(context).pending`, call `answer(id, text)` or `dismiss(id)`, and call `setShownInApp(true)` while that screen is in front. Call `forget(label)` when you revoke a client or replace its token, so the next one with that label can't read the old answers. While `hasPending()` is true, refuse tools that tap, type or press notification buttons, or a model could answer its own question. The droid-mcp app does both.

## Device

**Needs:** `ACCESS_NETWORK_STATE` (for `get_connectivity`).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_device_info` | Model, manufacturer, OS and SDK version, screen size | - |
| `get_battery_info` | Battery level, charging status, charging source | - |
| `get_connectivity` | Whether the active network is up, and whether it uses WiFi, cellular or Bluetooth | - |
| `get_storage_info` | Total, available and used storage in bytes | - |

## Screen

**Needs:** nothing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_screen_state` | Screen on/off, rotation, brightness, lock state | - |
| `get_display_info` | Resolution, density, refresh rate, HDR capability | - |

## Keyguard

**Needs:** nothing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_lock_state` | Whether the device is locked and the screen is on | - |
| `get_keyguard_info` | Whether a secure lock (PIN, pattern or password) is set, plus lock state | - |

## Telephony

**Needs:** `READ_PHONE_STATE` and `READ_PHONE_NUMBERS` (declared). `get_network_operator` needs neither; `get_call_state` needs `READ_PHONE_STATE`. `make_call` is registered only when `CALL_PHONE` is granted.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_phone_number` | Line-1 phone number, if the SIM provides it | - |
| `get_sim_info` | SIM serial, carrier, country, subscription ID, physical slot index | - |
| `get_network_operator` | Operator name, ID, MCC, MNC | - |
| `get_call_state` | Call state: idle, ringing or active | - |
| `make_call` | Call a number right away with the phone's own call screen. The person holding the phone does the talking. | `number` (required, 3-15 digits, optional leading `+`)<br>`speakerphone` (default false) |

`make_call` refuses emergency numbers, codes with `*` or `#`, and a second call while one is ringing or active. Its `status` is `calling`, `not_started` (nothing within 5 s: the call failed at once, or the phone is asking which SIM to use) or `unknown` (without `READ_PHONE_STATE`).

Fields a tool cannot read are null; unknown slot or subscription IDs are `-1`. The SIM serial is usually null on Android 10+.

## Network

**Needs:** `ACCESS_NETWORK_STATE`. `get_data_usage` also uses Usage access (`PACKAGE_USAGE_STATS`, granted in Settings) to apply the `days` window.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_data_usage` | Mobile data received and sent, in bytes | `days` (1-90, default 30) |
| `get_cellular_signal` | Signal strength: ASU, dBm, level | - |
| `is_vpn_active` | Whether the active network uses a VPN | - |

Without Usage access, `get_data_usage` falls back to since-boot `TrafficStats` totals and adds a `note`. `is_vpn_active` usually reports the VPN package as `"unknown"`.

## WiFi

**Needs:** `ACCESS_WIFI_STATE` and `ACCESS_FINE_LOCATION`. Without location permission, SSID and BSSID are hidden.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_wifi_info` | Current connection: SSID, BSSID, IP, link speed, RSSI, frequency | - |
| `list_saved_networks` | Saved networks. Always an empty list on Android 10+. | - |

## Bluetooth

**Needs:** `BLUETOOTH_CONNECT` on Android 12+; `BLUETOOTH` below that.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_bluetooth_status` | Adapter state and details | - |
| `list_paired_devices` | Bonded devices | - |

## Audio

**Needs:** nothing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_audio_devices` | Connected audio devices: ID, type, name, whether each is an output | - |

## USB

**Needs:** USB host support; no permission. Results include `has_permission`, which says whether the app may open the device.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_usb_devices` | Connected USB devices | - |
| `get_usb_device_info` | Descriptor details for one device, including interfaces and endpoints | `device_name` (required, from `list_usb_devices`) |

## NFC

**Needs:** `NFC` (install-time). The host app must pass each discovered tag to `NfcTagCache.update(tag)`; the droid-mcp app does while it is open.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_nfc_status` | Whether NFC is present and enabled | - |
| `read_nfc_tag` | NDEF data from the last scanned tag: read live if the tag is in range, otherwise cached data with `cached = true` | - |
| `write_nfc_tag` | Write one NDEF record to the last scanned tag. Fails if the tag is read-only or the record exceeds its capacity. | `type` (required, `text`/`uri`)<br>`content` (required) |

## Biometric

**Needs:** nothing (reads `BiometricManager`).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `check_biometric_availability` | Availability of strong biometric, weak biometric and device-credential authenticators | - |
| `get_biometric_enrollments` | Present and enrolled modalities (fingerprint, face) | - |

## Location

**Needs:** `ACCESS_FINE_LOCATION` or `ACCESS_COARSE_LOCATION` for `get_current_location`. `get_location_address` needs network access but no location permission.

In the background, `get_current_location` works only from a foreground service of type `location` (see [Camera](#camera)) or with "All the time" location.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_current_location` | Freshest cached fix across enabled providers. When nothing is cached (for example on a fresh device), requests a fresh fix from every enabled provider and waits up to 10 s. `source` is `cache` or `fresh`; check `timestamp`, since a cached fix can be old. | `accuracy` (`fine`/`coarse`, default `coarse`; only sets provider preference) |
| `get_location_address` | Reverse-geocode coordinates to an address with the platform `Geocoder` | `latitude` (required, -90 to 90)<br>`longitude` (required, -180 to 180) |

`get_current_location` returns an error when no provider produces a fix within 10 s.

## Sensors

**Needs:** nothing. A missing sensor returns an error.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_accelerometer` | Acceleration x, y, z (m/s²) | `duration_ms` (1-5000) |
| `get_gyroscope` | Rotation x, y, z (rad/s) | `duration_ms` (1-5000) |
| `get_light_level` | Ambient light (lux) | `duration_ms` (1-5000) |
| `get_proximity` | Distance (cm) and `is_near` (under 5 cm) | `duration_ms` (1-5000) |

Without `duration_ms`, each tool takes a single reading; with it, the tool collects readings for that long.

## Health

**Needs:** `ACTIVITY_RECOGNITION` on Android 10+ (for `get_step_count`).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_step_count` | Steps since the last reboot, from the step counter sensor. For daily steps use [Health Connect](#health-connect). | - |
| `get_activity_info` | Available motion sensors and their specs | - |

## Health Connect

**Needs:** Android 14+ and at least one of `READ_STEPS`, `READ_DISTANCE`, `READ_SLEEP`, `READ_HEART_RATE`, `READ_EXERCISE`, `READ_WEIGHT` (`android.permission.health.*`). Request `HealthConnectTools.requiredPermissions()` together with `optionalPermissions()`: a server in the background needs `READ_HEALTH_DATA_IN_BACKGROUND`, and `READ_HEALTH_DATA_HISTORY` opens data from more than 30 days before the grant.

Opt-in: `droid-mcp-health-connect` isn't in `droid-mcp-all`, because app stores ask every app that declares health permissions to justify them. Your app must also have an exported activity for `android.intent.action.VIEW_PERMISSION_USAGE` with the category `android.intent.category.HEALTH_PERMISSIONS` that says why it reads the data, or Android refuses the request. The host app's [manifest](../app/src/main/AndroidManifest.xml) shows one.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_health_summary` | Totals per day: steps, distance, sleep, exercise, heart rate, weight. Health Connect merges overlapping data from several apps. | `start_date` (YYYY-MM-DD, default `end_date`)<br>`end_date` (YYYY-MM-DD, default today); at most 31 days |
| `read_health_records` | Single entries, newest first: nights with sleep stages, workouts, heart rate, weigh-ins, steps | `type` (required, `steps`/`sleep`/`heart_rate`/`exercise`/`weight`)<br>`start_date` (YYYY-MM-DD, default 6 days before `end_date`)<br>`end_date` (YYYY-MM-DD, default today); at most 366 days<br>`limit` (1-100, default 20) |

The user picks the kinds of data one by one. `get_health_summary` lists those without access in `not_allowed` and leaves out keys without data. Without `READ_HEALTH_DATA_HISTORY`, Health Connect silently leaves out older data; both tools then set `incomplete_before` to the first day that is sure to be complete. Days run from midnight to midnight, so a night is split over two; `read_health_records` returns it whole, under the day it ends. Time awake doesn't count as sleep. Steps, distance, sleep and exercise come only from the apps on Health Connect's own list of data sources, so entries of an app the user took off it show up only in `read_health_records`. Both tools only read.

## Apps

**Needs:** nothing, except `get_app_usage`, which needs Usage access (`PACKAGE_USAGE_STATS`, granted in Settings) and returns an error without it. The module declares a `<queries>` entry for launcher activities, so on Android 11+ apps without a launcher activity are not visible.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_installed_apps` | Installed apps, with `total` and `truncated` when `limit` cuts the list | `query` (part of the name or package)<br>`include_system` (default false)<br>`limit` (1-100, default 50) |
| `get_app_info` | Details for one app | `package_name` (required) |
| `launch_app` | Launch an app | `package_name` (required) |
| `get_app_usage` | Screen time per app, most used first, from activity resume/pause, screen-off and reboot events. The home-screen launcher is left out. | `days` (1-7, default 1 = today since midnight)<br>`limit` (1-100, default 10)<br>`package_name` |

Android keeps only a few days of usage events, so `get_app_usage` caps `days` at 7. It reads a day further back so an app already open when the window starts is counted from the start. In split screen both visible apps count, so `total_seconds` can exceed the time the screen was on. Apps without a launcher activity come back with `app_label: null`.

The module declares `PACKAGE_USAGE_STATS` for `get_app_usage`. A host that doesn't want it in its manifest can remove it, and `get_app_usage` then returns its "Usage access not granted" error:

```xml
<uses-permission android:name="android.permission.PACKAGE_USAGE_STATS" tools:node="remove" />
```

## Alarms

**Needs:** `SET_ALARM` for alarms and timers. `create_reminder` is registered only when `READ_CALENDAR` and `WRITE_CALENDAR` are granted. `get_next_alarm` needs nothing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `create_alarm` | Set an alarm in the clock app | `hour` (required, 0-23)<br>`minute` (required, 0-59)<br>`message`<br>`days` (comma-separated, e.g. `mon,wed` or full names; empty means one-time; an unknown day is an error) |
| `create_timer` | Start a countdown timer in the clock app | `seconds` (required, ≥ 1)<br>`message` |
| `create_reminder` | Calendar event with an alert | `title` (required)<br>`datetime` (required, YYYY-MM-DD HH:mm)<br>`minutes_before` (≥ 0, default 10) |
| `get_next_alarm` | Next scheduled alarm clock: `has_alarm`, `trigger_time` (ISO local), `trigger_millis`, `creator_package` | - |

Android has no API to list alarms. `get_next_alarm` reports only the soonest alarm registered with `AlarmManager.setAlarmClock`, normally the clock app's.

## Settings

**Needs:** nothing for `get_settings` and `set_volume`. `set_brightness` is registered only when `WRITE_SETTINGS` is granted, and `toggle_wifi` only with `CHANGE_WIFI_STATE`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_settings` | Brightness, volume, WiFi, Bluetooth, airplane mode, auto-rotate | - |
| `set_brightness` | Set screen brightness (switches to manual mode) | `level` (required, 0-255) |
| `set_volume` | Set one stream's volume | `stream` (`media`/`ring`/`alarm`/`notification`, default `media`)<br>`level` (required, 0 to the stream's max) |
| `toggle_wifi` | Turn WiFi on or off. On Android 10+ this opens the system WiFi panel instead. | `enabled` (required) |

## Do Not Disturb

**Needs:** nothing for `get_dnd_status`. `set_dnd_mode` needs DND access (Settings > Do Not Disturb access).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_dnd_status` | DND status and interruption filter | - |
| `set_dnd_mode` | Set the DND mode and report the resulting `actual_mode` | `mode` (required, `off`/`priority`/`alarms`/`none`) |

On Android 15+, `set_dnd_mode` controls only the app's own DND rule, which the system merges with the user's settings.

## Flashlight

**Needs:** a camera with a flash.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `toggle_flashlight` | Turn the torch on or off | `enabled` (required) |
| `set_flashlight_brightness` | Set torch strength (Android 13+). `level` is mapped onto the device's strength range; without variable strength the torch just turns on. | `level` (required, 0-255; 0 turns it off) |

## Vibration

**Needs:** `VIBRATE`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `vibrate` | Vibrate for a duration | `duration_ms` (required, 1-10000)<br>`amplitude` (1-255, default: system) |
| `vibrate_pattern` | Vibrate a pattern of alternating off/on durations | `timings` (required, array of ms; each ≤ 10000, total ≤ 30000, out-of-range values are rejected)<br>`repeat` (index to repeat from, default -1 = no repeat) |
| `cancel_vibration` | Stop vibration this app started | - |

A repeating pattern runs until `cancel_vibration` is called, or for at most 60 s.

## Wallpaper

**Needs:** `SET_WALLPAPER`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_wallpaper_info` | Wallpaper dimensions and whether a live wallpaper is active | - |
| `set_wallpaper` | Set the wallpaper from an image file. Returns an error when device policy disallows it. | `path` (required, sandboxed to external storage)<br>`target` (`home`/`lock`/`both`, default `both`) |

## Ringtone

**Needs:** nothing for the read tools. `set_ringtone` needs `WRITE_SETTINGS` (Settings > Modify system settings).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_ringtones` | Available sounds of a type | `type` (`ringtone`/`notification`/`alarm`, default `ringtone`)<br>`limit` (1-100, default 50) |
| `get_active_ringtone` | Current default sound of a type | `type` (`ringtone`/`notification`/`alarm`, default `ringtone`) |
| `set_ringtone` | Set the default sound of a type | `uri` (required, a `content://` URI or `silent`; other schemes are rejected)<br>`type` (`ringtone`/`notification`/`alarm`, default `ringtone`) |

## Text-to-Speech

**Needs:** nothing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `speak_text` | Speak text aloud | `text` (required)<br>`language` (BCP-47, default `en`)<br>`pitch` (0.5-2.0, default 1.0)<br>`speed` (0.5-2.0, default 1.0) |
| `get_tts_info` | Default TTS engine and its languages | - |

## Print

**Needs:** an Activity for `print_content`. Pass one with `PrintTools.all(context) { currentActivity }`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_printers` | Installed print services and active print jobs | - |
| `print_content` | Open the system print dialog for text or HTML. Success means the dialog opened, not that anything printed; `job_id` may be null. | `content` (required)<br>`job_name` (default `droid-mcp print`)<br>`is_html` (default false; plain text is wrapped in HTML) |

## Intent and Share

**Needs:** nothing. All three tools return `background_activity_launch_blocked` when a background launch is blocked (see the note at the top).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `send_intent` | Fire an allowlisted intent | `action` (required, full action string: `android.intent.action.VIEW`/`DIAL`/`SEND`/`SENDTO`/`CHOOSER`/`SEARCH`/`WEB_SEARCH`/`EDIT`)<br>`data` (URI)<br>`type` (MIME type)<br>`package_name` (explicit target)<br>`extras` (object of string extras) |
| `share_content` | Share text through the share sheet | `text` (required)<br>`subject`<br>`type` (default `text/plain`) |
| `open_deep_link` | Open a URI with `ACTION_VIEW` | `uri` (required)<br>`package_name` |

Only the eight actions above are accepted, as full strings (for example `android.intent.action.DIAL`, not `DIAL`). Data URIs for `send_intent` and `open_deep_link` must use http, https, geo, tel, mailto, sms, smsto, mms, mmsto or market; any other scheme returns `uri_scheme_not_allowed`.

## Camera

**Needs:** `CAMERA`, plus `WRITE_EXTERNAL_STORAGE` on API 28. Photos are saved to `Pictures/droid-mcp` and videos to `Movies/droid-mcp`; `file_path` in the result is the MediaStore content URI.

Android gives a background app the camera only through a foreground service of type `camera`, started or updated while the app was on screen. With `droid-mcp-server-service`, declare the type and return it from `extraForegroundTypes()`; the droid-mcp app does. After a reboot, open the app once.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `take_photo` | Take a photo without a preview, preferring the back camera. Saves a full-resolution JPEG to the gallery. With `return_data`, also returns a downscaled copy as an image content block. | `return_data` (default false)<br>`max_dimension` (64-4096, default 1280)<br>`format` (`jpeg`/`png`, default `jpeg`)<br>`quality` (1-100, default 85; JPEG only) |
| `capture_video` | Record an H.264 MP4 video without audio, upright when the phone is held upright. The duration is counted from the first recorded frame; the call fails if the camera delivers no frame within 3 s. | `duration_sec` (1-60, default 10) |
| `get_camera_capabilities` | Cameras with facing, flash and maximum resolution | - |

`max_dimension`, `format` and `quality` apply only to the copy returned with `return_data`.

## Screenshot

**Needs:** screen-capture consent. Launch `DroidMcpCaptureService.consentIntent(context)` (on Android 14+ it asks for the whole screen, not one app) and pass the result to `DroidMcpCaptureService.start(context, serviceClass, resultCode, data)`. Declare that service (or a subclass with your own notification) with `android:foregroundServiceType="mediaProjection"`; Android 14+ requires it. It holds the projection until the user stops capture.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `capture_screen` | Screenshot saved to `Pictures/droid-mcp`. Returns the path and content URI, not the image itself. | `format` (`png`/`jpeg`, default `png`)<br>`quality` (1-100, default 90; JPEG only) |
| `record_screen` | Video of the screen (H.264, no sound) saved to `Movies/droid-mcp`. Returns the path and content URI when done. | `duration_sec` (1-60, default 10) |

`record_screen` returns only when the time is up, so to record actions, send their calls in parallel. In the droid-mcp app, allow `record_screen` for an hour first: taps and typing are refused while an approval waits. The longer side is at most 1920 pixels. `capture_screen` fails while a recording runs. If the user stops screen capture early, what was recorded is kept and `stopped_early` is true.

On API 28 without `WRITE_EXTERNAL_STORAGE` both save to the app cache (`saved_to = "cache"`). For an image returned inline, use `take_screenshot_via_a11y` or `capture_screen_quiet`.

## QR and Barcode

**Needs:** nothing. Scanning uses ML Kit and generation uses ZXing.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `scan_qr_code` | Decode a QR code from an image | `image_uri` (required) |
| `scan_barcode` | Decode a 1D barcode (EAN-13, EAN-8, UPC-A, UPC-E, Code-128, Code-39) from an image. For QR codes use `scan_qr_code`. | `image_uri` (required) |
| `generate_qr_code` | Generate a QR code PNG, returned as an image content block | `text` (required)<br>`size` (100-1000, default 300) |

`image_uri` is a `file://` path on external storage or a `content://` URI. The host app's own content authorities are refused. Neither scan tool opens the camera.

## ML Kit

**Needs:** nothing. The tools use bundled on-device models; `image_path` is sandboxed to external storage.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `recognize_text` | Extract text from an image | `image_path` (required) |
| `label_image` | Label image contents | `image_path` (required)<br>`min_confidence` (0.0-1.0, default 0.5) |
| `detect_faces` | Face bounding boxes, smile and eye-open probabilities, head angles. Does not identify faces. | `image_path` (required) |

## Web

**Needs:** `INTERNET` (install-time).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `web_search` | Search DuckDuckGo; returns title, URL and snippet per result | `query` (required)<br>`limit` (1-50, default 5) |
| `fetch_webpage` | Fetch an http(s) URL and return its readable text. Reads at most 5 MB of the body. | `url` (required)<br>`max_length` (characters, ≥ 1, default 2000) |

By default both tools block loopback, private, link-local and similar addresses. The check runs before any connection is opened: hostnames are checked at DNS resolution and IP literals before the request. Redirects are followed manually (at most 5) so each hop is checked the same way, and a redirect to a non-http(s) URL is refused. `WebTools.all(context, allowPrivateNetwork = true)` turns the block off.

## Playback

> [!NOTE]
> Needs Notification access (Settings > Notification access). The host must register a `NotificationListenerService` and call `NotificationListenerHolder.set(componentName)`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `get_now_playing` | Currently playing media from active sessions | - |
| `media_control` | Send a playback command. Without `package_name`, targets the first active session. | `command` (required, `play`/`pause`/`stop`/`next`/`previous`)<br>`package_name` |

## Notification Reply

> [!NOTE]
> Needs Notification access. The host's listener service must extend `McpNotificationListenerServiceBase` (it fills the notification store these tools read) and be registered with `NotificationListenerHolder.set(componentName)`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `list_notifications` | Every active notification from other apps, newest first. Ongoing ones (media players, running services) are skipped unless `include_ongoing` is true, and so is a bundle's summary ("3 new messages") while its messages show. `text` is the expanded body when the app provides one. | `limit` (1-100, default 20)<br>`package_name`<br>`include_ongoing` (default false) |
| `list_notification_history` | Notifications from the last 24 hours, dismissed ones included, newest first. `is_showing` says whether one is still there. Only with `includeHistory` (see below). | `limit` (1-100, default 20)<br>`package_name`<br>`query` (in the title or text) |
| `list_repliable_notifications` | Active notifications that have a free-form RemoteInput reply action | `limit` (1-100, default 20) |
| `reply_to_notification` | Reply through a notification's RemoteInput action. Success means the PendingIntent fired, not that the app delivered the message. | `key` (required)<br>`text` (required) |
| `dismiss_notification` | Cancel a notification by key | `key` (required) |
| `invoke_notification_action` | Trigger a non-reply action, such as Mark as read | `key` (required)<br>`action_label` (case-insensitive substring)<br>`action_index` (≥ 0)<br>Pass one of `action_label` or `action_index`. |

History is off by default. In the app it's Tools > "Keep notification history". In the SDK, call `NotificationHistory.start(context)` once the user has agreed and pass `includeHistory = true` to `NotificationsReplyTools.all`; `stop(context)` deletes everything. It keeps up to 1,000 notifications, 200 per app, in the app's private storage and out of backups. Ongoing ones, bundle summaries, the app's own, those that you or their app hide from the lock screen and those that look like a one-time code are left out. Hiding all notifications from the lock screen doesn't count. A client that may not use `list_notifications` can't read it.

## Notification Watch

**Needs:** the same listener setup as [Notification Reply](#notification-reply).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `watch_notifications` | Register a filter on newly posted notifications; returns a `watch_id` | At least one of:<br>`package_name` (exact)<br>`sender_pattern` (substring of title)<br>`keyword` (substring of text, big text, sub text or ticker)<br>Optional:<br>`ttl_seconds` (60-86400, default 3600)<br>`fire_on_update` (default false) |
| `wait_for_notification` | Wait for the next match and return it, on a new watch or an earlier one. `matched` is false when none came in time; call again with the `watch_id` to go on without missing any. | `watch_id`, or the filters of `watch_notifications`<br>`wait_seconds` (1-55, default 50) |
| `unwatch_notifications` | Remove a watch. An unknown ID succeeds with `removed = false`. | `watch_id` (required) |
| `list_notification_watches` | Active watches with remaining TTL | - |
| `poll_notification_watch` | Notifications a watch matched, oldest first (up to 50 buffered per watch) | `watch_id` (required)<br>`clear` (default true) |

`wait_for_notification` also returns updates of a notification that already matched, since chat apps add a person's next message to the one that is showing. Each wait keeps its watch for at least 10 minutes more, and a new wait with the same filter reuses the idle one. The host app's own notifications never match, and neither does the same message posted again.

Android 15+ hides the title and text of notifications it considers sensitive (one-time codes, but others too) from apps like this one. `sender_pattern` can't match those; filter by `package_name` or `keyword` instead.

Filters combine with AND, and substring matches ignore case. A watch fires once per notification key unless `fire_on_update` is set, and sees only notifications posted after it was registered. At most 50 watches can be active.

Hosts can also collect `NotificationListenerBus.events`, a `SharedFlow<NotificationEvent>` with the notification's key, package, texts, category, channel, flags, times and action labels.

## Accessibility

> [!NOTE]
> The user must enable the host's accessibility service (Settings > Accessibility), which must extend `DroidMcpAccessibilityService`. Without it, tools return `accessibility_not_enabled` or a not-connected error.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `query_screen` | The active window's UI tree as a flat node list, ranked clickable > has text > scrollable > rest. Truncation keeps the top-ranked nodes. Password text is masked. | `max_nodes` (1-2000, default 500) |
| `find_node` | Nodes matching a selector | selector (see below)<br>`limit` (1-200, default 20) |
| `wait_for_text` | Wait until text appears or the window changes. Returns `status` `matched` or `timeout`; a timeout is not an error. | `condition` (`text`/`window_change`, default `text`)<br>`text` (required when `condition` is `text`)<br>`timeout_ms` (100-60000, default 5000)<br>`poll_ms` (50-2000, default 200) |
| `click_node` | `ACTION_CLICK` on the matched node, or on its nearest clickable ancestor if the node itself refuses (e.g. the row or tab around a label) | selector<br>`index` (≥ 0, default 0) |
| `long_click_node` | `ACTION_LONG_CLICK` on the matched node, or its nearest long-clickable ancestor | selector<br>`index` (≥ 0, default 0) |
| `set_node_text` | Replace an editable node's text (`ACTION_SET_TEXT`). A read-only node returns `node_not_editable`. | `text` (required, the new value)<br>selector, with `match_text` in place of `text`<br>`index` (≥ 0, default 0) |
| `scroll_node` | Scroll the matched node, or its nearest scrollable ancestor (so matching an item label scrolls its list) | selector<br>`index` (≥ 0, default 0)<br>`direction` (`forward`/`backward`, default `forward`) |
| `gesture` | Dispatch a stroke through a list of points | `points` (required, at least 2 `[x, y]` pairs)<br>`duration_ms` (10-3000, default 300) |
| `global_action` | Perform a system action | `action` (required, `back`/`home`/`recents`/`notifications`/`quick_settings`/`power_dialog`/`lock_screen`/`screenshot`) |
| `get_active_window_info` | Foreground package, root class, window ID | - |
| `take_screenshot_via_a11y` | Screenshot without a MediaProjection prompt, returned as an image content block (Android 11+) | `format` (`jpeg`/`png`, default `jpeg`)<br>`quality` (1-100, default 80; JPEG only)<br>`max_dimension` (64-4096, default 1280) |
| `tap` | Tap at screen coordinates | `x` (required, ≥ 0)<br>`y` (required, ≥ 0) |
| `long_press` | Long-press at screen coordinates | `x` (required, ≥ 0)<br>`y` (required, ≥ 0)<br>`duration_ms` (100-5000, default 800) |
| `find_and_tap` | Find a node and click it, or its nearest clickable ancestor. Returns `node_not_found` if nothing matches. | `match` (required)<br>`match_kind` (`text`/`desc`/`id`/`class`, default `text`)<br>`case_insensitive` (default true; substring kinds only) |
| `scroll_to_find` | Scroll until `match` appears: the largest scrollable container scrolls itself, or gets swiped when it won't. Returns `found`, `scrolls` and the matched `node`, or `scroll_exhausted`. | `match` (required, case-insensitive substring of text or description)<br>`direction` (`down`/`up`/`left`/`right`, default `down`; `down` reveals content below)<br>`max_scrolls` (1-20, default 5) |

**Seeing the result.** `tap`, `long_press`, `find_and_tap`, `click_node`, `long_click_node`, `set_node_text`, `scroll_node`, `gesture` and `global_action` also take `return_changes` (default false). With it they wait for the screen to settle (3 s at most) and add `screen`: whether it `changed`, the new or changed `elements` with the `center` to tap, and the texts that are `gone`. That saves a `query_screen` call after each step. It needs `query_screen` to be allowed for the client, and masks passwords the same way.

**Selector.** `text` (case-insensitive substring of text or content description), `view_id`, `class_name`, `package_name` (exact matches). At least one is required; they combine with AND. `index` picks among multiple matches. Ancestor fallback climbs at most 8 levels.

`take_screenshot_via_a11y` needs Android 11+.

## IME

> [!NOTE]
> The host's IME service must extend `DroidMcpInputMethodService`. The user must enable it in keyboard settings and select it in the IME picker.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `is_ime_active` | Whether the droid-mcp keyboard is active with an editor bound. Use it to gate the other tools. | - |
| `type_text` | Commit text at the cursor | `text` (required)<br>`return_changes` (default false) |
| `commit_keystroke` | Send a named key | `key` (required, `enter`/`backspace`/`del`/`tab`/`escape`/`up`/`down`/`left`/`right`/`home`/`end`/`page_up`/`page_down`)<br>`return_changes` (default false) |
| `delete_text` | Delete characters around the cursor. At least one count must be above 0. | `before` (0-2000, default 0)<br>`after` (0-2000, default 0)<br>`return_changes` (default false) |
| `set_selection` | Move the cursor (equal `start` and `end`) or select a range | `start` (required, ≥ 0)<br>`end` (required, ≥ `start`) |
| `get_text_around_cursor` | Text before and after the cursor. Password fields are refused with `password_field`. | `before` (1-2000, default 200)<br>`after` (1-2000, default 200) |
| `switch_to_previous_ime` | Switch back to the previous keyboard | - |

The editing tools (`type_text`, `commit_keystroke`, `delete_text`, `set_selection`, `get_text_around_cursor`) return an error when no text field is focused, with a separate message when the droid-mcp keyboard isn't the active one. Focus a field first, for example with `find_and_tap`.

`return_changes` works as in [Accessibility](#accessibility): the result says what the typing changed on screen, such as search suggestions. It needs the accessibility service to be on and `query_screen` to be allowed for the client; without either, nothing is typed and the error says so.

## Overlay

**Needs:** `SYSTEM_ALERT_WINDOW` (Settings > Display over other apps). Without it both tools return `overlay_permission_missing`.

| Tool | What it does | Parameters |
|------|--------------|------------|
| `guide_user` | Point the user at a spot on screen (ring and arrow) with a short instruction, and wait for **Done** or **Close**. Touches pass through to the real control. Returns `result` (`done`/`closed`/`timeout`/`replaced`/`cleared`, or `shown` without waiting) and `waited_ms`. | `left`, `top`, `right`, `bottom` (required, screen pixels, as `find_node` / `query_screen` report)<br>`message` (required, cut at 300 chars)<br>`wait` (default true)<br>`timeout_seconds` (5-240, default 120) |
| `clear_guide` | Remove the guide, e.g. one shown with `wait=false` | - |

Android hides app overlays over system Settings and permission dialogs, so the guide doesn't show there. The module also has `OverlayController`, a host-only floating button.

## Shell: Shizuku or root

**Needs:** `droid-mcp-shizuku` (Shizuku running and permitted) or `droid-mcp-root` (a rooted device). Both run these 17 tools with the same names and results; register one. Setup, `ShellPolicy`, the `run_shell` allowlist, error codes and limits are in [SHELL.md](SHELL.md).

| Tool | What it does | Parameters |
|------|--------------|------------|
| `install_apk` | Silent `pm install`. An APK outside `/data/local/tmp/` is copied there first, since the package installer can't read shared storage; the copy is deleted afterwards. | `path` (required, absolute, ends in `.apk`, no `..`)<br>`replace` (default true, adds `-r`) |
| `uninstall_app` | Silent `pm uninstall` | `package_name` (required)<br>`keep_data` (default false; true adds `-k`) |
| `clear_app_data` | `pm clear`: wipe data and cache | `package_name` (required) |
| `force_stop_app` | `am force-stop` | `package_name` (required) |
| `disable_app` | `pm disable-user --user 0`. Reversible and idempotent. | `package_name` (required) |
| `enable_app` | `pm enable`. Idempotent. | `package_name` (required) |
| `grant_permission` | `pm grant` a permission the app declares. Idempotent. | `package_name` (required)<br>`permission` (required) |
| `revoke_permission` | `pm revoke`. Idempotent. Not affected by `ShellPolicy`. | `package_name` (required)<br>`permission` (required) |
| `list_app_permissions` | Requested and granted permissions, parsed from `dumpsys package` | `package_name` (required) |
| `put_secure_setting` | `settings put secure` | `key` (required)<br>`value` (required) |
| `put_global_setting` | `settings put global` | `key` (required)<br>`value` (required) |
| `put_system_setting` | `settings put system` | `key` (required)<br>`value` (required) |
| `get_top_window` | Foreground package and activity from `dumpsys window` | - |
| `set_app_standby_bucket` | `am set-standby-bucket`. Idempotent. | `package_name` (required)<br>`bucket` (required, `active`/`working_set`/`frequent`/`rare`/`restricted`) |
| `make_app_inactive` | `am set-inactive <pkg> true`. Idempotent. | `package_name` (required) |
| `capture_screen_quiet` | `screencap -p` with no consent prompt or indicator, returned as a PNG image content block. Virtual displays can't be captured. | `display` (≥ 0, default 0) |
| `run_shell` | Run a command the host allowlisted with `ShellAllowlist.set(...)`. Returns `exit_code`, `stdout`, `stderr` and truncation flags. | `command` (required)<br>`args` (array; argv form, no shell splitting)<br>`max_stdout_bytes` (1024-65536, default 8192; also caps stderr) |

---

## Resources and prompts

Both are opt-in on the builder.

**Resources.** Add a provider with `addResourceProvider(...)` (or `registerResourceProvider` at runtime). A provider:

- lists nothing without its permissions
- is visible only while the tool serving the same data is (so gating or read-only mode hides it too)
- goes through `confirmToolCalls` whenever that tool would
- is audited as `resources/read`

| Provider | URIs | Listed up front | Contents |
|----------|------|-----------------|----------|
| `MediaTools.resources(context)` | `content://media/external/images/media/{id}`, `content://media/external/video/media/{id}` | The 50 most recent photos and videos | The file as a base64 blob, up to 10 MB |
| `FilesTools.resources()` | `file://<storage root>/{+path}` | Nothing | UTF-8 text files up to 1 MB as exact text; anything else, including larger text, as a blob up to 10 MB. Same sandbox as the file tools. The path may be raw (`#`, `?` and spaces are part of the name) or percent-encoded. |
| `ContactsTools.resources(context)` | `droidmcp://contacts/{id}` | Nothing | JSON, the shape `read_contact` returns |
| `CalendarTools.resources(context)` | `droidmcp://calendar/{date}` (`yyyy-MM-dd` or `today`) | `droidmcp://calendar/today` | JSON, the shape `read_calendar` returns, up to 100 events |
| `NotificationsReplyTools.resources(context)` | `droidmcp://notifications/active` | That URI, while notification access is on | JSON, the shape `list_notifications` returns, up to 50 |
| `SmsTools.resources(context)` | `droidmcp://sms/inbox` | That URI, with `READ_SMS` | JSON, the shape `read_messages` returns for the inbox, up to 20 |

Clients can subscribe to the last two and hear when they change; the host sends the updates ([Live resources](PAIRING.md#live-resources)).

**Prompts.** `addBuiltInPrompts()` adds the prompts below. Each is listed only while every tool it needs is registered and enabled, so read-only mode hides `message_contact`.

| Prompt | Arguments | Uses |
|--------|-----------|------|
| `daily_briefing` | `date` (yyyy-MM-dd, default today) | `read_calendar`, plus `list_notifications` and `read_messages` when available |
| `what_did_i_miss` | `since` (HH:mm or yyyy-MM-dd HH:mm, default 8 hours ago) | `list_notifications`, plus `list_notification_history`, `read_call_log` and `read_messages` when available |
| `triage_notifications` | - | `list_notifications` |
| `message_contact` | `contact` (required), `intent` (required) | `search_contacts`, then `send_message` only after the user confirms |
| `device_health_check` | - | `get_battery_info`, `get_storage_info`, `get_connectivity` |

Add your own by implementing `McpPrompt` and calling `addPrompt(...)`.

**Completion.** Clients that support `completion/complete` autocomplete prompt arguments and resource-template variables while the user types:

| Prompt or template | Argument | Suggestions |
|--------------------|----------|-------------|
| `daily_briefing` | `date` | Today, the next six days, then yesterday |
| `message_contact` | `contact` | Matching contact names, through `search_contacts` |
| `droidmcp://calendar/{date}` | `date` | `today`, then the same dates as `daily_briefing` |

Add your own by overriding `McpPrompt.complete(...)` or `ResourceProvider.complete(...)`. `CompletionContext.callTool` may only use visible, read-only tools that need no confirmation, so a suggestion never changes anything. A completion that takes over 5 s answers empty.

**Change notifications.** Registering or removing tools or providers, or changing gating, sends `list_changed` to clients that asked for it on a `subscriptions/listen` stream. See [PAIRING.md](PAIRING.md#endpoint).
