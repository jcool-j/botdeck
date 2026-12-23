# Chat wallpaper provenance

BotDeck's bundled color sets use the exact light and dark color values from
`defaultColorsLight` and `defaultColorsDark` in [Telegram for Android's
WallpapersListActivity.java](https://github.com/DrKLO/Telegram/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/WallpapersListActivity.java#L154-L230).
Copyright Nikolai Kudashov, 2013-2018. That source file is licensed GNU GPL
version 2 or later. BotDeck adapted the tables into Kotlin in December 2026 and
distributes this adaptation under [GNU GPL version 3](../LICENSE).

BotDeck implements static four-corner rendering. Its default now overlays
[Telegram Android’s default pattern](telegram/README.md) on the first color set.
User photos and custom palettes stay unmodified. Animated rendering, the logo
and the server-provided wallpaper catalog are excluded.
