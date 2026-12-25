package com.antest1.gotobrowser.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import com.antest1.gotobrowser.Activity.SettingsViewModel
import com.antest1.gotobrowser.Constants.PREF_MOD_KCCP_LANG_PATCH
import com.antest1.gotobrowser.Helpers.chs.ChsConfig
import com.antest1.gotobrowser.Helpers.ko.KoPackState
import com.antest1.gotobrowser.Helpers.ko.KoPackStore
import com.antest1.gotobrowser.Helpers.ko.KoPatch
import com.antest1.gotobrowser.R

/**
 * The Korean in-game patch: its switch and, while it is on, the font and the downloaded data.
 * Turning it on starts the download; the reload is asked for once the data is there.
 */
@Composable
fun KoSettingsSection(
    viewModel: SettingsViewModel?,
    enabled: Boolean,
    onToggled: (Boolean) -> Unit,
    onSettingChanged: (String) -> Unit
) {
    val isPreview = LocalInspectionMode.current || viewModel == null
    val context = LocalContext.current
    val supported = isPreview || remember { KoPatch.isSupported() }
    val color = MaterialTheme.colorScheme.onSurface.let { if (supported) it else it.copy(alpha = 0.38f) }
    val pending = LocalPendingRefreshKeys.current

    val toggle: (Boolean) -> Unit = { next ->
        if (!isPreview) {
            val kccpWasOn = viewModel.isKccpPatchEnabled
            val chsWasOn = viewModel.isChsPatchEnabled
            viewModel.onKoPatchToggled(next)
            onToggled(next)
            if (next && kccpWasOn) onSettingChanged(PREF_MOD_KCCP_LANG_PATCH)
            if (next && chsWasOn) onSettingChanged(ChsConfig.KEY_ENABLED)
            onSettingChanged(KoPatch.PREF_ENABLED)
        }
    }

    SectionHeader(R.string.settings_mod_group_ko)
    ListItem(
        headlineContent = {
            SettingTitle(stringResource(R.string.settings_mod_ko_enable), color, KoPatch.PREF_ENABLED in pending)
        },
        supportingContent = {
            Text(
                stringResource(if (supported) R.string.settings_mod_ko_summary else R.string.settings_mod_ko_unsupported),
                color = color
            )
        },
        trailingContent = { Switch(checked = enabled, enabled = supported, onCheckedChange = toggle) },
        modifier = if (supported) Modifier.clickable { toggle(!enabled) } else Modifier
    )
    HorizontalDivider()
    if (!enabled) return

    val fonts = listOf(
        ListOption(KoPatch.FONT_DEFAULT, stringResource(R.string.settings_mod_ko_font_pretendard)),
        ListOption(KoPatch.FONT_NOTO, stringResource(R.string.settings_mod_ko_font_noto))
    )
    var font by remember { mutableStateOf(if (isPreview) KoPatch.FONT_DEFAULT else KoPatch.font(context)) }
    var choosing by remember { mutableStateOf(false) }
    val beforeChange = LocalBeforeSettingChange.current
    ListItem(
        headlineContent = {
            SettingTitle(
                stringResource(R.string.settings_mod_ko_font), MaterialTheme.colorScheme.onSurface,
                KoPatch.PREF_FONT in pending
            )
        },
        supportingContent = {
            Text(fonts.firstOrNull { it.value == font }?.title ?: font, color = MaterialTheme.colorScheme.onSurface)
        },
        modifier = Modifier.clickable { choosing = true }
    )
    HorizontalDivider()
    if (choosing) {
        ListOptionDialog(
            title = stringResource(R.string.settings_mod_ko_font),
            options = fonts,
            selected = font,
            onSelect = {
                choosing = false
                if (it != font && !isPreview) {
                    // The shown value, so that putting an untouched default back counts as no change.
                    beforeChange(KoPatch.PREF_FONT, font)
                    KoPatch.setFont(context, it)
                    font = it
                    onSettingChanged(KoPatch.PREF_FONT)
                }
            },
            onDismiss = { choosing = false }
        )
    }

    val state = if (isPreview) KoPackState(version = "1.0.0")
    else KoPackStore.getState(context).observeAsState(KoPackState()).value
    ClickRow(
        title = R.string.settings_mod_ko_data,
        summaryText = when {
            state.busy && state.total > 0 ->
                stringResource(R.string.settings_mod_ko_data_downloading, state.done, state.total)
            state.busy -> stringResource(R.string.settings_mod_ko_data_checking)
            state.failed -> stringResource(R.string.settings_mod_ko_data_failed)
            state.version != null -> stringResource(R.string.settings_mod_ko_data_installed, state.version)
            else -> stringResource(R.string.settings_mod_ko_data_none)
        },
        onClick = { if (!isPreview) KoPackStore.check(context) }
    )
}
