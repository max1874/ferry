package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64

enum class ThemeChoice { System, Light, Dark }
enum class MessageSize(val sp: Int) { Small(14), Standard(16), Large(20) }
enum class Spacing(val gap: Int) { Comfortable(20), Compact(8) }
enum class PasteChoice { Ask, Queue }
enum class StorageStyle(val label: String) { Ring("Ring (default)"), Line("Continuous line"), Segments("Segments") }

data class DisplayOptions(
    val alias: String = "", val photo: String? = null, val theme: ThemeChoice = ThemeChoice.System,
    val size: MessageSize = MessageSize.Standard, val spacing: Spacing = Spacing.Comfortable,
    val automaticImages: Boolean = true,
    val linkCards: Boolean = true, val groupFiles: Boolean = true, val offerTextFile: Boolean = true,
    val paste: PasteChoice = PasteChoice.Ask,
    val automaticYouTubeThumbnails: Boolean = true,
    val showStorageIndicator: Boolean = true, val storageStyle: StorageStyle = StorageStyle.Ring,
    val playBar: Boolean = true,
    /** Seconds a new message lives by default; 0 = Don't expire. */
    val defaultExpiry: Long = 0,
) {
    fun encode(): String = JSONObject().put("alias", alias).put("photo", photo).put("theme", theme.name)
        .put("size", size.name).put("spacing", spacing.name)
        .put("autoImages", automaticImages).put("cards", linkCards).put("group", groupFiles)
        .put("offerTextFile", offerTextFile).put("paste", paste.name)
        .put("autoYouTubeThumbnails", automaticYouTubeThumbnails)
        .put("showStorageIndicator", showStorageIndicator).put("storageStyle", storageStyle.name).put("playBar", playBar)
        .put("defaultExpiry", defaultExpiry).toString()

    companion object {
        private inline fun <reified T : Enum<T>> JSONObject.option(key: String, default: T): T =
            enumValues<T>().find { it.name == optString(key) } ?: default
        fun decode(encoded: String): DisplayOptions = JSONObject(encoded).run {
            DisplayOptions(optString("alias").take(64), optString("photo").takeIf { it.length in 1..MAX_PHOTO_ENCODING },
                option("theme", ThemeChoice.System), option("size", MessageSize.Standard), option("spacing", Spacing.Comfortable),
                optBoolean("autoImages", true), optBoolean("cards", true), optBoolean("group", true),
                optBoolean("offerTextFile", true), option("paste", PasteChoice.Ask),
                automaticYouTubeThumbnails = optBoolean("autoYouTubeThumbnails", true),
                showStorageIndicator = optBoolean("showStorageIndicator", true), storageStyle = option("storageStyle", StorageStyle.Ring),
                playBar = optBoolean("playBar", true),
                defaultExpiry = (opt("defaultExpiry") as? Number)?.toLong()?.takeIf { Durations.valid(it) } ?: 0L)
        }
    }
}

private const val MAX_PHOTO_ENCODING = 160_000

/** Never retain the provider URL, original bytes, animation or metadata. Only a small local raster survives. */
internal fun headerPhoto(input: InputStream): String {
    val out = ByteArrayOutputStream(); val buffer = ByteArray(8192)
    while (true) {
        val n = input.read(buffer); if (n < 0) break
        require(out.size() + n <= FerryFile.MAX_INLINE_IMAGE_BYTES) { "Choose a raster photo under 8 MiB." }; out.write(buffer, 0, n)
    }
    val bytes = out.toByteArray(); val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    requireNotNull(previewSampleSize(options.outWidth, options.outHeight)) { "Unsupported or oversized photo." }
    var sample = 1
    while (maxOf(options.outWidth, options.outHeight) > 144 * sample) sample *= 2
    options.inJustDecodeBounds = false; options.inSampleSize = sample
    // The stored PNG has no EXIF, so bake the camera's orientation into this small copy.
    val bitmap = oriented(bytes, requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) { "Unsupported photo." })
    return try {
        require(bitmap.width in 1..144 && bitmap.height in 1..144) { "Unsupported photo dimensions." }
        out.reset(); check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Could not prepare photo." }
        Base64.getEncoder().encodeToString(out.toByteArray()).also { require(it.length <= MAX_PHOTO_ENCODING) }
    } finally { bitmap.recycle() }
}

internal fun decodeHeaderPhoto(encoded: String): Bitmap? = runCatching {
    require(encoded.length <= MAX_PHOTO_ENCODING)
    val bytes = Base64.getDecoder().decode(encoded)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..144 && bounds.outHeight in 1..144)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}.getOrNull()
