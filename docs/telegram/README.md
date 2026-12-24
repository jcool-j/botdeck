# Telegram Android UI in BotDeck

[Telegram source listing](https://telegram.org/apps#source-code) links DrKLO/Telegram,
now [TelegramMessenger/Telegram-Android, pinned here to 13.4.6, 4a0740dc](https://github.com/TelegramMessenger/Telegram-Android/tree/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main).
Paths below are relative to TMessagesProj/src/main at that revision.

Copyright Nikolai Kudashov, 2013-2018 and Telegram Android contributors.
Telegram for Android is licensed under GNU GPL v2 or later (see the source listing,
headers including ui/ActionBar/BackDrawable.java and the [upstream license](LICENSE)).
BotDeck uses the later-version option under [GNU GPL v3](../../LICENSE).
Changes made for BotDeck on 2026-12-23. No warranty. Preserve notices, licenses
and changes. When distributing an APK, provide the complete corresponding
source for that exact build, including scripts and input assets, under GPLv3
section 6 (for downloads, offer equivalent source access alongside the binary).
BotDeck is independent. No Telegram logo, launcher, account or protocol code is included.

## Source map

* Every path in [SHA256SUMS](SHA256SUMS) is under res/. Vectors and density
  assets are original bytes with tg_ prepended under app/src/main/res.
  raw/default_pattern.svg is included here and rendered as drawable-nodpi/tg_pattern.png.
  Run python3 docs/telegram/import.py from the repository root with Inkscape to
  reproduce. Builds require neither the network import nor Inkscape.
* Java sources below are in java/org/telegram/ui/. TelegramDrawables.kt
  ports ActionBar/MessageDrawable.generatePath (full text shape and tail,
  mirrored for incoming, reduced corners for neighbors, outline for local hits),
  ActionBar/BackDrawable.draw (zero rotation reflected for Hebrew), and
  Components/AvatarDrawable.getColorIndex with ActionBar/ThemeColors gradients.
  BotDeck uses local initials, no remote profile downloads.
* MainActivity.kt adapts the light defaults of ActionBar/ThemeColors.java and
  night values of assets/darkblue.attheme, increasing secondary text contrast.
  ActionBar/Theme.createDefaultWallpaper informed the layered mask over
  [existing palettes](../wallpaper-sources.md). Static gradients replace native
  animation and blur. Photos remain local and do not receive the pattern.
* Independent Android View layouts follow ActionBar/ActionBar.getCurrentActionBarHeight,
  Cells/DialogCell (70 dp minimum, 52 dp avatar, inset divider), DialogsActivity
  (compose button), Cells/ChatMessageCell, Components/ChatActivityEnterView,
  ActionBar/BottomSheet, ActionBar/ActionBarMenuItem and Cells/TextSettingsCell.
  Motion uses Components/CubicBezierInterpolator.EASE_OUT_QUINT. Heights grow
  with fonts. Android handles keyboard, picker, sharing and document viewer UI.
  The full views depend on Telegram account controllers, TLRPC models, image
  loading and native rendering. Importing these would add a second client.
  BotDeck retains Bot API permissions, explicit downloads and local search.
* ReplyCell.kt ports the gesture decisions from ChatActivity.java
  processTouchEvent (lines 5170–5279), adapted to a Hebrew rightward drag
  in ScrollView with child cancellation, 0.4 cm tracking distance, horizontal
  dominance of 3:1, 80 dp clamp, 50 dp threshold, haptic feedback and rebound.
  ChatMessageCell.checkReplyTouchEvent and didPressReplyMessage informed the
  preview hit area. The lookup is local to the active bot, chat and topic.
  The [Bot API ReplyParameters](https://core.telegram.org/bots/api#replyparameters)
  implementation in Composer.kt uses the exact selected text, UTF-16 offset,
  and clipped formatting entities from the received message or caption.
  It does not retain a second copy of the replied-to message or download history.

* Navigation changes dated 2026-12-23 adapt the first visible row and offset
  strategy in [DialogsActivity.java](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java#L2030-L2048)
  to ReadingPosition.kt with local IDs and in-memory positions. The return
  target in Composer.kt and MainActivity.kt follows
  [ChatActivity.onPageDownClicked](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java#L11319-L11335)
  and returnToMessageId (line 18240). BotDeck offers separate actions to
  return to a reply and to reach the bottom. Both actions use local messages only.
  See the [Hebrew navigation review](../navigation-review-he.md).

* Manual mentions follow [ChatActivity's cursor-driven completion](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java#L2203-L2205)
  with the existing Telegram close icon. The local implementation replaces the account adapter
  with scoped message senders and an explicit [admin request](https://core.telegram.org/bots/api#getchatadministrators).
  A selection inserts a handle or a [user link](https://core.telegram.org/bots/api#formatting-options)
  using [UTF-16 entity offsets](https://core.telegram.org/bots/api#messageentity).
  Draft links stay in memory. Sent messages store only link ranges and IDs for subsequent editing.

## In-chat search (2026-12-24)

* [ChatActivity.java](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java#L11192-L11226)
  provides the layout pattern for the bottom search container. See also lines
  4320 (header icon), 18292–18308 (replace page-down controls with up/down
  navigation) and 28519–28533 (one-based count and empty state).
* BotDeck adapts these controls in MainActivity.enterChatSearch and ChatSearchPanel,
  reusing the vendored tg_outline_header_search, tg_ic_ab_close and the
  TelegramBack drawable rotated for the two directions. Existing asset credits apply.
  ChatSearch implements local matching and UTF-16 highlighting over stored messages
  for one bot, chat and topic. No Telegram account search controller, server
  history query or search analytics is included.

## On-device search across chats (2026-12-24)

[DialogsActivity.java](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java#L3291-L3336)
informs search collapse, live text changes and the dedicated results view. See also
lines 1826 (selected dialog), 2030–2048 (visible row offset) and 3143 (search field).
MainActivity reuses TelegramBack, tg_ic_ab_close, tg_outline_header_search
and the existing avatar styling. The Android ListView adapter and LocalSearch.kt
use BotDeck's local keys and retained messages. BotDeck does not import SearchViewPager,
account services, remote search, recent searches or Telegram's contact database.

## Long lists and chat updates (2026-12-24)

[DialogsActivity.java](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java#L2030-L2048)
captures the first visible dialog and its top offset. See also the adapter at
[lines 4562–4569](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java#L4562-L4569).
BotDeck adapts this to an Android ListView with a search header, stable local
chat IDs and a per-screen adapter. DialogRow keeps the existing DialogCell
geometry and avatar styling. MessageRows.kt is BotDeck's own local update
algorithm for the existing ReplyCell and TelegramBubble views. There are no
new assets, client dependencies, history requests or persistent caches.

## Composer focus and explicit sends (2026-12-24)

BotDeck adapts the touch-exploration guard in
[ChatActivityEnterView.setFieldFocused](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java#L15253-L15283).
See also its editing flow around line 14525 and confirmation callback around
lines 11769–11795. The composer reuses the existing Telegram send, edit and
close artwork. BotDeck's selection snapshots, scoped in-flight lock, Hebrew
live region and handling of ambiguous Bot API writes are local implementations.
No additional assets, account code, server drafts or delivery receipts were imported.

## User-selected uploads (2026-12-24)

The confirmation uses the existing BottomSheet layout adaptation, tg_msg_input_attach2
and tg_ic_ab_close. See the cancel control dispatch in
[ChatMessageCell](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java#L15192)
and [ChatActivity](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java#L42419-L42423).
BotDeck gates cancellation at the start of the multipart request. The Bot API
has no equivalent to Telegram's account-side send queue. The byte counter
measures local payload reads. The server acknowledgement is tracked separately.
No new assets or account dependencies were imported.

## Incoming photos and documents (2026-12-24)

PhotoZoom.kt adapts the focus translation, 3× double-tap target and pan bounds in
[PhotoViewer.onDoubleTap](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java#L21148-L21169)
and [updateMinMax](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java#L18978-L19004).
Copyright Nikolai Kudashov, 2013–2018, GPL v2 or later. BotDeck uses Kotlin,
a single Android image matrix and native gesture detectors, with accessible
zoom controls. Existing tg_msg_download and tg_ic_ab_close artwork is reused.
No Telegram account gallery, file loader, sharing service or prefetch was
imported. MediaSession and the cancellable Bot API download are local code.

## Vertical photo dismissal (2026-12-24)

PhotoDismiss adapts the drag threshold, direction test and offset from
[PhotoViewer.onTouchEvent](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java#L19270-L19306)
and the [release threshold](https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java#L19411-L19422).
Copyright Nikolai Kudashov, 2013–2018, GPL v2 or later, adapted here under GPL v3.
BotDeck keeps the secure background and toolbar fixed, resets on cancellation
or direction reversal, blocks dismissal after a second pointer, and provides
Hebrew accessibility actions when touch exploration reserves the gesture.

## Offline previews

These are Robolectric API 34 native renders of the activity content at 390 × 790 mdpi,
using an English device configuration. Fixture is the synthetic bot name.
Run `gradle testDebugUnitTest` to regenerate the JPEGs under
`app/build/reports/botdeck/`. The screenshots do not include system bars,
keyboard, external activities or any real account data.

| רשימת צ׳אטים | שיחה ביום | שיחה בלילה |
| --- | --- | --- |
| ![רשימת צ׳אטים בעברית](list.jpg) | ![שיחה וציטוט במצב יום](chat.jpg) | ![שיחה וציטוט במצב לילה](night.jpg) |
