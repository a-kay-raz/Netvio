package com.netvio.ui.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netvio.ui.settings.components.SettingsScaffold
import com.netvio.ui.settings.components.SettingsV3Divider
import com.netvio.ui.settings.components.SettingsV3SectionLabel
import com.netvio.ui.settings.components.SettingsV3Slab
import com.netvio.ui.settings.components.SettingsV3Tokens
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.AppSmallFontFamily
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.LocalAmoledMode

private data class LicenseItem(
    val name: String,
    val author: String,
    val license: String,
)

private val OpenSourceLibraries = listOf(
    LicenseItem("Jetpack Compose & Material 3", "Google LLC", "Apache 2.0"),
    LicenseItem("Haze Glass Blur", "Chris Banes", "Apache 2.0"),
    LicenseItem("Coil 3 Image Loader", "Coil Contributors", "Apache 2.0"),
    LicenseItem("KotlinX Coroutines & Serialization", "JetBrains s.r.o.", "Apache 2.0"),
    LicenseItem("OkHttp HTTP/3 Client", "Square, Inc.", "Apache 2.0"),
)

/**
 * Full-screen Open-source licenses sub-page.
 */
@Composable
fun OpenSourceLicensesPage(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isAmoled = LocalAmoledMode.current

    SettingsScaffold(
        title = "Open-source licenses",
        onBack = onBack,
        modifier = modifier,
    ) { _ ->
        SettingsV3SectionLabel(title = "Libraries & notices")
        SettingsV3Slab(isAmoled = isAmoled) {
            OpenSourceLibraries.forEachIndexed { idx, lib ->
                if (idx > 0) SettingsV3Divider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 56.dp)
                        .padding(horizontal = Dimens.spacing16, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = lib.name,
                            style = TextStyle(
                                fontFamily = AppFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp,
                                color = SettingsV3Tokens.TextPrimary,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = lib.author,
                            style = TextStyle(
                                fontFamily = AppSmallFontFamily,
                                fontSize = 12.sp,
                                color = SettingsV3Tokens.TextSecondary,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = lib.license,
                        style = TextStyle(
                            fontFamily = AppSmallFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 11.sp,
                            color = SettingsV3Tokens.TextSecondary,
                        ),
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.08f))
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing20))
    }
}
