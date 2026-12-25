/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */
 
package com.libremobileos.sidebar.ui.sidebar

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.android.settingslib.spa.widget.preference.MainSwitchPreference
import com.android.settingslib.spa.widget.preference.Preference
import com.android.settingslib.spa.widget.preference.PreferenceModel
import com.android.settingslib.spa.widget.preference.SwitchPreference
import com.android.settingslib.spa.widget.preference.SwitchPreferenceModel
import com.android.settingslib.spa.widget.scaffold.SettingsScaffold
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.service.SidebarMonitorService

@Composable
fun SidebarSettingsPage(
    viewModel: SidebarSettingsViewModel
) {
    val context = LocalContext.current
    var mainChecked = rememberSaveable { mutableStateOf(viewModel.getSidebarEnabled()) }
    val allApps by viewModel.appListFlow.collectAsState()
    val pinnedCount = remember(allApps) { allApps.count { it.isSidebarApp } }

    SettingsScaffold(
        title = stringResource(R.string.sidebar_label),
        actions = {
            IconButton(onClick = {
                val intent = Intent(context, SidebarCustomizationActivity::class.java)
                context.startActivity(intent)
            }) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = stringResource(R.string.sidebar_customization_title)
                )
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
        ) {
            val autoEnableChecked = rememberSaveable {
                mutableStateOf(viewModel.getAutoEnableSelectedAppsEnabled())
            }

            fun syncMonitorService(masterOn: Boolean, autoEnableOn: Boolean) {
                val intent = Intent(context, SidebarMonitorService::class.java)
                if (autoEnableOn && !masterOn) {
                    context.startService(intent)
                } else {
                    context.stopService(intent)
                }
            }

            MainSwitchPreference(object : SwitchPreferenceModel {
                override val title = stringResource(R.string.enable_sideline)
                override val checked = { mainChecked.value }
                override val changeable = { viewModel.isEnabled }
                override val onCheckedChange: (Boolean) -> Unit = {
                    mainChecked.value = it
                    viewModel.setSidebarEnabled(it)
                    syncMonitorService(it, autoEnableChecked.value)
                }
            })

            val autoEnableSummary = stringResource(R.string.sidebar_auto_enable_selected_apps_summary)
            SwitchPreference(
                model = object : SwitchPreferenceModel {
                    override val title = stringResource(R.string.sidebar_auto_enable_selected_apps)
                    override val summary = { autoEnableSummary }
                    override val checked = { autoEnableChecked.value }
                    override val changeable = { viewModel.isEnabled }
                    override val onCheckedChange: (Boolean) -> Unit = {
                        autoEnableChecked.value = it
                        viewModel.setAutoEnableSelectedAppsEnabled(it)
                        syncMonitorService(mainChecked.value, it)
                    }
                }
            )

            if (autoEnableChecked.value) {
                val perAppConfigSummary = stringResource(R.string.sidebar_per_app_config_summary)
                Preference(
                    model = object : PreferenceModel {
                        override val title = stringResource(R.string.sidebar_per_app_config)
                        override val summary = { perAppConfigSummary }
                        override val onClick = {
                            val intent = Intent(context, SidebarPerAppConfigActivity::class.java)
                            context.startActivity(intent)
                        }
                    }
                )
            }

            // Always allow configuring app suggestions and pinned apps even when Sidebar is OFF,
            // and open pinned apps in a dedicated full-screen scrollable page with search.
            SidebarSettingSwitch(
                title = stringResource(R.string.sidebar_predicted_apps),
                summary = stringResource(R.string.sidebar_predicted_apps_summary),
                isChecked = viewModel.getPredictedAppsEnabled(),
                onCheckedChange = { viewModel.setPredictedAppsEnabled(it) }
            )

            val pinnedAppsSummary = if (pinnedCount > 0) {
                stringResource(R.string.sidebar_pinned_apps_count_summary, pinnedCount)
            } else {
                stringResource(R.string.sidebar_pinned_apps_summary)
            }
            Preference(
                model = object : PreferenceModel {
                    override val title = stringResource(R.string.sidebar_app_setting_label)
                    override val summary = { pinnedAppsSummary }
                    override val onClick = {
                        val intent = Intent(context, SidebarPinnedAppsActivity::class.java)
                        context.startActivity(intent)
                    }
                }
            )
        }
    }
}

@Composable
fun SidebarSettingSwitch(
    title: String,
    summary: String?,
    isChecked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    var myChecked = rememberSaveable { mutableStateOf(isChecked) }
    SwitchPreference(
        model = object : SwitchPreferenceModel {
            override val title = title
            override val summary = { summary ?: "" }
            override val checked = { myChecked.value }
            override val onCheckedChange: (Boolean) -> Unit = {
                myChecked.value = it
                onCheckedChange(it)
            }
        },
    )
}
