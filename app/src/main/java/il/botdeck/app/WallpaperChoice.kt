package il.botdeck.app

import java.util.UUID

internal data class WallpaperChat(val botId: Long, val chatId: Long) {
    val preferenceKey: String get() = "chat_${botId}_$chatId"
}

internal sealed interface WallpaperChoice {
    data object Original : WallpaperChoice
    data class Preset(val index: Int) : WallpaperChoice
    data class Photo(val name: String) : WallpaperChoice

    fun encode(): String = when (this) {
        Original -> "original"
        is Preset -> "preset:$index"
        is Photo -> "photo:$name"
    }

    companion object {
        private val photoName = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.jpg")
        fun freshPhoto() = Photo("${UUID.randomUUID()}.jpg")

        fun decode(value: String?): WallpaperChoice? {
            if (value == "original") return Original
            value?.removePrefix("preset:")?.takeIf { it != value }?.toIntOrNull()?.let { index ->
                if (index in 0 until BundledWallpaperPalettes.count) return Preset(index)
            }
            value?.removePrefix("photo:")?.takeIf { it != value && photoName.matches(it) }?.let { return Photo(it) }
            return null
        }

        fun resolve(chat: String?, global: String?): WallpaperChoice = decode(chat) ?: decode(global) ?: Original
    }
}
