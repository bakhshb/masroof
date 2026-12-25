package com.baraa.masroof.presentation.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.R
import com.baraa.masroof.presentation.common.MasroofSecondaryScaffold
import androidx.compose.material3.MaterialTheme
import com.baraa.masroof.presentation.common.MasroofText as Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.ui.theme.MasroofSpacing
import com.baraa.masroof.presentation.common.MasroofTextStyles

object SettingsSpacing {
    val sectionGap = MasroofSpacing.sectionGap
    val groupGap = MasroofSpacing.listItemGap
}

/** A settings page under its back bar: one scrolling column of sections. */
@Composable
internal fun SettingsScrollScreen(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    MasroofSecondaryScaffold(title, onBack, stringResource(R.string.settings_back), actions = actions) { contentModifier ->
        Column(contentModifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(SettingsSpacing.sectionGap), content = content)
    }
}

/** A list that did not load: the failure and a retry. */
@Composable
internal fun SettingsLoadFailed(onRetry: () -> Unit) {
    Text(stringResource(R.string.settings_update_failed), color = MaterialTheme.colorScheme.error)
    com.baraa.masroof.presentation.common.MasroofOutlinedButton(onRetry) { Text(stringResource(R.string.dashboard_retry)) }
}

@Composable
fun SettingsGroupTitle(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        title,
        modifier = modifier,
        style = MasroofTextStyles.sectionTitle,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
fun SettingsScreenHeader(
    bank: Bank,
    hint: String,
    modifier: Modifier = Modifier,
    onOpenBank: (() -> Unit)? = null,
) {
    com.baraa.masroof.presentation.common.MasroofCard(modifier.then(if (onOpenBank != null) Modifier.clickable(onClick = onOpenBank) else Modifier)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(MasroofSpacing.sectionHeaderGap)) {
            com.baraa.masroof.presentation.common.MasroofIconTile(com.baraa.masroof.presentation.common.MasroofIcons.moneyMovement,
                com.baraa.masroof.ui.theme.MasroofThemeExtras.extendedColors.accountSoft,
                com.baraa.masroof.ui.theme.MasroofThemeExtras.extendedColors.account)
            com.baraa.masroof.presentation.common.MasroofGuidanceLabel(settingsBankLabel(bank), hint,
                style = MasroofTextStyles.screenLabel, contentColor = MaterialTheme.colorScheme.onSurface)
        }
    }
}
