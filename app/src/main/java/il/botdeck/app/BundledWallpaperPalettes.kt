/*
 * Color preset values adapted from Telegram for Android.
 * Copyright Nikolai Kudashov, 2013-2018.
 * Original source licensed under GNU GPL v2 or later; this adaptation uses GPL v3.
 * See docs/wallpaper-sources.md for provenance and changes.
 */
package il.botdeck.app

internal object BundledWallpaperPalettes {
    private val light = arrayOf(
        intArrayOf(0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884),
        intArrayOf(0x8DC0EB, 0xB9D1EA, 0xC6B1EF, 0xEBD7EF),
        intArrayOf(0x97BEEB, 0xB1E9EA, 0xC6B1EF, 0xEFB7DC),
        intArrayOf(0x8ADBF2, 0x888DEC, 0xE39FEA, 0x679CED),
        intArrayOf(0xB0CDEB, 0x9FB0EA, 0xBBEAD5, 0xB2E3DD),
        intArrayOf(0xDAEAC8, 0xA2B4FF, 0xECCBFF, 0xB9E2FF),
        intArrayOf(0xDCEB92, 0x8FE1D6, 0x67A3F2, 0x85D685),
        intArrayOf(0xEAA36E, 0xF0E486, 0xF29EBF, 0xE8C06E),
        intArrayOf(0xFFC3B2, 0xE2C0FF, 0xFFE7B2, 0xF8CECE),
        intArrayOf(0xD3DFEA),
        intArrayOf(0xA5C5DB),
        intArrayOf(0x6F99C8),
        intArrayOf(0xD2E3A9),
        intArrayOf(0xA4D48E),
        intArrayOf(0x7DBB6E),
        intArrayOf(0xE6DDAE),
        intArrayOf(0xD5BE91),
        intArrayOf(0xCBA479),
        intArrayOf(0xEBC0B9),
        intArrayOf(0xE0A79D),
        intArrayOf(0xC97870),
        intArrayOf(0xEBB9C8),
        intArrayOf(0xE09DB7),
        intArrayOf(0xD27593),
        intArrayOf(0xDAC2ED),
        intArrayOf(0xD3A5E7),
        intArrayOf(0xB587D2),
        intArrayOf(0xC2C2ED),
        intArrayOf(0xA5A5E7),
        intArrayOf(0x7F7FD0),
        intArrayOf(0xC2E2ED),
        intArrayOf(0xA5D6E7),
        intArrayOf(0x7FBAD0),
        intArrayOf(0xD6C2B9),
        intArrayOf(0x9C8882),
        intArrayOf(0x000000),
    )

    private val dark = arrayOf(
        intArrayOf(0x1E3557, 0x151A36, 0x1C4352, 0x2A4541),
        intArrayOf(0x1D223F, 0x1D1832, 0x1B2943, 0x141631),
        intArrayOf(0x203439, 0x102028, 0x1D3C3A, 0x172635),
        intArrayOf(0x1C2731, 0x1A1C25, 0x27303B, 0x1B1B21),
        intArrayOf(0x3A1C3A, 0x24193C, 0x392E3E, 0x1A1632),
        intArrayOf(0x2C211B, 0x44332A, 0x22191F, 0x3B2D36),
        intArrayOf(0x1E3557, 0x182036, 0x1C4352, 0x16263A),
        intArrayOf(0x111236, 0x14424F, 0x0B2334, 0x3B315D),
        intArrayOf(0x2D4836, 0x172B19, 0x364331, 0x103231),
        intArrayOf(0x1D2D3C),
        intArrayOf(0x111B26),
        intArrayOf(0x0B141E),
        intArrayOf(0x1F361F),
        intArrayOf(0x131F15),
        intArrayOf(0x0E1710),
        intArrayOf(0x2F2E27),
        intArrayOf(0x2A261F),
        intArrayOf(0x191817),
        intArrayOf(0x432E30),
        intArrayOf(0x2E1C1E),
        intArrayOf(0x1F1314),
        intArrayOf(0x432E3C),
        intArrayOf(0x2E1C28),
        intArrayOf(0x1F131B),
        intArrayOf(0x3C2E43),
        intArrayOf(0x291C2E),
        intArrayOf(0x1D1221),
        intArrayOf(0x312E43),
        intArrayOf(0x1E1C2E),
        intArrayOf(0x141221),
        intArrayOf(0x2F3F3F),
        intArrayOf(0x212D30),
        intArrayOf(0x141E20),
        intArrayOf(0x272524),
        intArrayOf(0x191716),
        intArrayOf(0x000000),
    )

    val count: Int get() = light.size
    fun colors(index: Int, night: Boolean): IntArray = (if (night) dark else light)[index].copyOf()
}
