package com.max1874.ferry

import org.json.JSONObject

enum class ThemeChoice { System, Light, Dark }
enum class MessageSize(val sp: Int) { Small(14), Standard(16), Large(20) }
enum class Spacing(val gap: Int) { Comfortable(20), Compact(8) }
enum class PasteChoice { Ask, Queue }
enum class StorageStyle(val label: String) { Ring("Ring (default)"), Line("Continuous line"), Segments("Segments") }

data class DisplayOptions(
    val alias: String = "",
    val photo: String? = null,
    val theme: ThemeChoice = ThemeChoice.System,
    val size: MessageSize = MessageSize.Standard,
    val spacing: Spacing = Spacing.Comfortable,
    val automaticImages: Boolean = true,
    // An installation without local profile preferences must not erase a profile already on the server.
    val aliasConfigured: Boolean = false,
    val photoConfigured: Boolean = false,
    val offerTextFile: Boolean = true,
    val paste: PasteChoice = PasteChoice.Ask,
    val showStorageIndicator: Boolean = true,
    val storageStyle: StorageStyle = StorageStyle.Ring,
    val favorites: Boolean = true,
    val groupFiles: Boolean = true,
    /** The server's link preview switch, read from the server and never stored on this device. */
    val linkCards: Boolean = false,
    val automaticYouTubeThumbnails: Boolean = false,
    val inlineMedia: Boolean = true,
    val playBar: Boolean = true,
    val defaultExpiry: Long = 0,
    val expiringMessages: Boolean = true,
    val autoCleanup: Boolean = true,
    val tags: Boolean = true,
    val compactMedia: Boolean = true,
    val customTimeZone: Boolean = false,
    val deviceTimeZone: String = FerryTimeZones.deviceDefault(),
) {
    val profileConfigured: Boolean get() = aliasConfigured || photoConfigured
    fun encode(): String = JSONObject().put("alias", alias).put("photo", photo).put("theme", theme.name)
        .put("size", size.name).put("spacing", spacing.name).put("autoImages", automaticImages)
        .put("aliasConfigured", aliasConfigured).put("photoConfigured", photoConfigured)
        .put("offerTextFile", offerTextFile).put("paste", paste.name)
        .put("showStorageIndicator", showStorageIndicator).put("storageStyle", storageStyle.name).put("favorites", favorites).put("groupFiles", groupFiles).put("autoYouTube", automaticYouTubeThumbnails).put("inlineMedia", inlineMedia).put("playBar", playBar).put("defaultExpiry", defaultExpiry).put("expiringMessages", expiringMessages).put("autoCleanup", autoCleanup).put("tags", tags).put("compactMedia", compactMedia)
        .put("customTimeZone", customTimeZone).put("deviceTimeZone", deviceTimeZone).toString()

    companion object {
        private inline fun <reified T : Enum<T>> JSONObject.option(key: String, fallback: T): T =
            enumValues<T>().find { it.name == optString(key) } ?: fallback

        fun decode(encoded: String): DisplayOptions = JSONObject(encoded).run {
            val alias = (opt("alias") as? String)?.takeIf(::validProfileName).orEmpty()
            val photo = (opt("photo") as? String)?.takeIf { it.length in 1..MAX_PHOTO_ENCODING }
            val expiry = when (val raw = opt("defaultExpiry")) { is Int -> raw.toLong(); is Long -> raw; else -> 0L }
            val timeZone = (opt("deviceTimeZone") as? String)?.takeIf(FerryTimeZones::supported)
            DisplayOptions(alias, photo, option("theme", ThemeChoice.System), option("size", MessageSize.Standard),
                option("spacing", Spacing.Comfortable), optBoolean("autoImages", true),
                optBoolean("aliasConfigured", alias.isNotEmpty()), optBoolean("photoConfigured", photo != null),
                optBoolean("offerTextFile", true), option("paste", PasteChoice.Ask),
                optBoolean("showStorageIndicator", true), option("storageStyle", StorageStyle.Ring), optBoolean("favorites", true), optBoolean("groupFiles", true), false, optBoolean("autoYouTube", false), optBoolean("inlineMedia", true), optBoolean("playBar", true), expiry.takeIf(Durations::valid) ?: 0L, optBoolean("expiringMessages", true), optBoolean("autoCleanup", true), optBoolean("tags", true), optBoolean("compactMedia", true),
                optBoolean("customTimeZone", false) && timeZone != null, timeZone ?: FerryTimeZones.deviceDefault())
        }
    }
}

internal fun validProfileName(value: String): Boolean = value.toByteArray(Charsets.UTF_8).size <= 64 && value.none(Char::isISOControl)

internal val FerryUiState.showsExpiry: Boolean get() = display.expiringMessages && !legacyFeed
