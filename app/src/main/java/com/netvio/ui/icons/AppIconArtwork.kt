package com.netvio.ui.icons

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.netvio.data.icons.AppIconManager
import com.netvio.data.icons.AppIconOption

/**
 * Artwork renderer for the free launcher icons; previews render from
 * `app/src/main/assets/app_icons/`.
 */
@Composable
fun AppIconArtwork(
    icon: AppIconOption?,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val localBitmap = remember(icon?.id) {
        icon?.let { AppIconManager.loadPreviewBitmap(context, it.assetPath) }
    }
    val accent = icon?.accentColor ?: Color.White

    Box(
        modifier = modifier
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        accent.copy(alpha = 0.28f),
                        Color(0xFF0A0C12),
                    )
                )
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (localBitmap != null) {
            Image(
                bitmap = localBitmap,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Outlined.PlayArrow,
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = 0.72f),
                modifier = Modifier.fillMaxSize(0.46f),
            )
        }
    }
}
