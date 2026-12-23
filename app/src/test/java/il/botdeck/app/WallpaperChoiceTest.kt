package il.botdeck.app

import org.junit.Assert.*
import org.junit.Test

class WallpaperChoiceTest {
    @Test fun localOverridesDefaultAndResetRestoresDefault() {
        assertEquals(WallpaperChoice.Preset(1), WallpaperChoice.resolve("preset:1", "preset:2"))
        assertEquals(WallpaperChoice.Preset(2), WallpaperChoice.resolve(null, "preset:2"))
        assertEquals(WallpaperChoice.Original, WallpaperChoice.resolve("original", "preset:2"))
        assertEquals(WallpaperChoice.Original, WallpaperChoice.resolve(null, null))
    }

    @Test fun chatKeysSeparateBotsAndSignedChatIds() {
        assertNotEquals(WallpaperChat(123L, -456L).preferenceKey, WallpaperChat(123L, 456L).preferenceKey)
        assertNotEquals(WallpaperChat(123L, -456L).preferenceKey, WallpaperChat(789L, -456L).preferenceKey)
        assertEquals("chat_9876543210_-1001234567890", WallpaperChat(9876543210L, -1001234567890L).preferenceKey)
    }

    @Test fun photoFilenamesRoundTripWithoutAllowingFilePaths() {
        val photo = WallpaperChoice.freshPhoto()
        assertEquals(photo, WallpaperChoice.decode(photo.encode()))
        assertNotEquals(photo, WallpaperChoice.freshPhoto())
        assertNull(WallpaperChoice.decode("photo:../secret.jpg"))
        assertNull(WallpaperChoice.decode("photo:content://gallery/something.jpg"))
        assertNull(WallpaperChoice.decode("preset:999999"))
        assertNull(WallpaperChoice.decode("preset:-1"))
        assertNull(WallpaperChoice.decode("photo:nothing.jpg"))
    }

    @Test fun bundledTelegramPalettesMatchLightAndDark() {
        assertEquals(36, BundledWallpaperPalettes.count)
        assertArrayEquals(intArrayOf(0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884), BundledWallpaperPalettes.colors(0, false))
        assertArrayEquals(intArrayOf(0x1E3557, 0x151A36, 0x1C4352, 0x2A4541), BundledWallpaperPalettes.colors(0, true))
        for (index in 0 until BundledWallpaperPalettes.count) {
            val size = if (index < 9) 4 else 1
            assertEquals(size, BundledWallpaperPalettes.colors(index, false).size)
            assertEquals(size, BundledWallpaperPalettes.colors(index, true).size)
            val preset = WallpaperChoice.Preset(index)
            assertEquals(preset, WallpaperChoice.decode(preset.encode()))
        }
    }
}
