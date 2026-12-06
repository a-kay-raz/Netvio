package com.netvio.ui.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.netvio.data.profile.CustomAvatarRepository
import com.netvio.data.profile.DEFAULT_AVATAR_ID
import com.netvio.data.profile.normalizeProfileAvatarId
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.NetvioGlassTokens

/**
 * Universal circular profile avatar component for Netvio.
 * Seamlessly resolves 8 preset avatars from assets/profiles/, custom cropped user uploads,
 * legacy preset drawables, and URI schemes.
 */
@Composable
fun ProfileAvatarImage(
    avatarId: String,
    modifier: Modifier = Modifier,
    size: Dp = Dimens.spacing48,
    borderColor: Color? = null,
    borderWidth: Dp = 2.dp,
    contentDescription: String? = "Profile Avatar",
) {
    val context = LocalContext.current

    // Upstream avatar redesign: 8 default avatars (default1-8.webp). Gift avatars
    // are dropped in Netvio, so a stale "gift:" id falls back to the default avatar.
    val effectiveAvatarId = remember(avatarId) {
        normalizeProfileAvatarId(avatarId).let { if (it.startsWith("gift:")) DEFAULT_AVATAR_ID else it }
    }

    val imageModel: Any? = remember(effectiveAvatarId) {
        when {
            effectiveAvatarId.startsWith("custom:") -> {
                val fileName = effectiveAvatarId.removePrefix("custom:")
                val file = CustomAvatarRepository.getAvatarFile(context, fileName)
                if (file.exists()) file else "file:///android_asset/profiles/default1.webp"
            }
            effectiveAvatarId.startsWith("file://") || effectiveAvatarId.startsWith("content://") -> {
                effectiveAvatarId
            }
            effectiveAvatarId.startsWith("/") -> {
                val file = java.io.File(effectiveAvatarId)
                if (file.exists()) file else "file:///android_asset/profiles/default1.webp"
            }
            else -> {
                val normalizedId = normalizeProfileAvatarId(effectiveAvatarId)
                "file:///android_asset/profiles/$normalizedId.webp"
            }
        }
    }

    Box(
        modifier = modifier
            .size(size)
            .aspectRatio(1f)
            .clip(CircleShape)
            .then(
                if (borderColor != null && borderWidth > 0.dp) {
                    Modifier.border(borderWidth, borderColor, CircleShape)
                } else {
                    Modifier
                }
            )
            .background(NetvioColors.SurfaceLow),
        contentAlignment = Alignment.Center,
    ) {
        if (avatarId.isBlank()) {
            AvatarPlaceholderBox(size = size, contentDescription = contentDescription)
        } else if (imageModel != null) {
            var isLoadError by remember(imageModel) { mutableStateOf(false) }
            if (isLoadError) {
                AvatarPlaceholderBox(size = size, contentDescription = contentDescription)
            } else {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(imageModel)
                        .build(),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Crop,
                    onError = { isLoadError = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            AvatarPlaceholderBox(size = size, contentDescription = contentDescription)
        }
    }
}

@Composable
private fun AvatarPlaceholderBox(
    size: Dp,
    contentDescription: String?
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NetvioColors.SurfaceSubtle)
            .border(NetvioGlassTokens.HairlineWidth, NetvioGlassTokens.HairlineBorder, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Outlined.Person,
            contentDescription = contentDescription,
            tint = NetvioColors.TextWhite54,
            modifier = Modifier.size(size * 0.5f)
        )
    }
}
