package com.netvio.ui.settings.pages

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.netvio.ui.components.LocalSnackbarController
import com.netvio.ui.settings.components.OpenSettingsSectionHeader
import com.netvio.ui.settings.components.SettingsScaffold
import com.netvio.ui.theme.Dimens
import com.netvio.ui.tv.TvCompanionPanel

@Composable
fun TvCompanionSettingsPage(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbarController = LocalSnackbarController.current

    SettingsScaffold(
        title = "TV Companion",
        onBack = onBack,
        modifier = modifier
    ) { _ ->
        OpenSettingsSectionHeader(
            title = "Pair & control your TV",
            description = "Connect a TV, control playback and push setup"
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        TvCompanionPanel(
            onShowMessage = { msg -> snackbarController.show(msg) },
            showHeaderTitle = false
        )

        Spacer(modifier = Modifier.height(Dimens.spacing24))
    }
}
