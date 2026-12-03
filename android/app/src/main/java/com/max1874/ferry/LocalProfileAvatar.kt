package com.max1874.ferry

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp

/** Draw only the small raster already stored in local display preferences. */
@Composable
internal fun LocalProfileAvatar(photo: String?, size: Dp, decorative: Boolean = false) {
    val bitmap = remember(photo) { photo?.let(::decodeHeaderPhoto)?.asImageBitmap() }
    Box(Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center) {
        if (bitmap != null) {
            Image(bitmap, if (decorative) null else "Local profile photo", Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Filled.Person, if (decorative) null else "No profile photo", Modifier.size(size * 0.65f),
                tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}
