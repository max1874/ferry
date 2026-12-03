package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp

@Composable
internal fun SenderAvatar(profile: SenderProfile?, local: DisplayOptions?, photos: Map<String, Bitmap?>,
    size: Dp, load: (String, String) -> Unit) {
    if (local?.photoConfigured == true) {
        LocalProfileAvatar(local.photo, size, decorative = true)
        return
    }
    val revision = profile?.photo
    val key = if (profile != null && revision != null) "${profile.id}:$revision" else null
    if (key != null && !photos.containsKey(key)) LaunchedEffect(key) { load(profile!!.id, revision!!) }
    val bitmap = key?.let(photos::get)
    if (bitmap == null) LocalProfileAvatar(null, size, decorative = true)
    else Image(bitmap.asImageBitmap(), null, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
}
