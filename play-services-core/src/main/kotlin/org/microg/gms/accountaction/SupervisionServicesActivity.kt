/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.gcm.GcmDatabase
import org.microg.gms.gcm.GcmPrefs

/** The supervisor starts GOOGLE_SERVICES for a result after Android accepts the profile owner. */
class SupervisionServicesActivity : ComponentActivity() {
    private val account by lazy { IntentCompat.getParcelableExtra(intent, "account", Account::class.java) }
    private var registered by mutableStateOf(false)
    private var messaging by mutableStateOf(false)

    private fun isCurrentSetup(account: Account) =
        SupervisionActivity.isSupervisor(this, callingPackage) && SupervisionActivity.isProfileOwner(this) &&
            SupervisionTokenProvider.isActive(account)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = account ?: return finish()
        if (intent.action != "com.google.android.gms.auth.GOOGLE_SERVICES" || intent.getStringExtra("variant") != "kids" ||
            !isCurrentSetup(account)) return finish()

        setContent {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.auth_supervision_services), Modifier.padding(16.dp), style = MaterialTheme.typography.headlineMedium)
                    Text(stringResource(R.string.auth_supervision_review, account.name), Modifier.padding(16.dp))
                    HorizontalDivider()
                    UserInterventionCommonComponent(stringResource(R.string.service_name_checkin),
                        stringResource(R.string.auth_supervision_registration), null, registered) {
                        startActivity(Intent(ACTION_CHECKIN).setPackage(packageName))
                    }
                    UserInterventionCommonComponent(stringResource(R.string.service_name_mcs),
                        stringResource(R.string.auth_supervision_messaging), null, messaging) {
                        startActivity(Intent(ACTION_GCM).setPackage(packageName))
                    }
                    Row(Modifier.align(Alignment.End).padding(16.dp)) {
                        val primary = colorResource(R.color.login_blue_theme_primary)
                        TextButton(onClick = { finish() }, colors = ButtonDefaults.textButtonColors(contentColor = primary)) {
                            Text(stringResource(android.R.string.cancel))
                        }
                        Button(enabled = registered && messaging, colors = ButtonDefaults.buttonColors(containerColor = primary), onClick = {
                            if (isCurrentSetup(account)) setResult(RESULT_OK)
                            finish()
                        }) { Text(stringResource(R.string.auth_supervision_continue)) }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        lifecycleScope.launch {
            val (checkin, push) = withContext(Dispatchers.IO) {
                val app = GcmDatabase(this@SupervisionServicesActivity).use { it.getApp(SupervisionActivity.SUPERVISION_PACKAGE) }
                val allowed = app?.allowRegister ?: !GcmPrefs.get(this@SupervisionServicesActivity).confirmNewApps
                isCheckinEnabled() to (isGcmEnabled() && allowed)
            }
            registered = checkin
            messaging = push
        }
    }
}
