/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.ui.AskPushPermission
import org.microg.gms.ui.buildAlertDialog

/** Handles the GOOGLE_SERVICES request from Family Link after it becomes the profile owner. */
class SupervisionServicesActivity : AppCompatActivity() {
    private val account by lazy { IntentCompat.getParcelableExtra(intent, "account", Account::class.java) }
    private val settingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        showServicesDialog()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent.action != "com.google.android.gms.auth.GOOGLE_SERVICES" ||
            intent.getStringExtra("variant") != "kids"
        ) {
            return finish()
        }
        showServicesDialog()
    }

    private fun isCurrentSetup(account: Account): Boolean =
        SupervisionActivity.isSupervisor(this, callingPackage) &&
                SupervisionActivity.isProfileOwner(this) &&
                SupervisionTokenProvider.isActive(account)

    private fun showServicesDialog() {
        val account = account ?: return finish()
        if (!isCurrentSetup(account)) return finish()

        lifecycleScope.launch {
            val required = withContext(Dispatchers.IO) { requiredSetting() }
            if (isFinishing) return@launch
            buildAlertDialog()
                .setTitle(R.string.auth_supervision_services)
                .setMessage(getString(R.string.auth_supervision_review, account.name))
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .setPositiveButton(required?.first ?: R.string.auth_supervision_continue) { _, _ ->
                    if (!isCurrentSetup(account)) return@setPositiveButton finish()
                    if (required != null) {
                        settingsLauncher.launch(required.second)
                    } else {
                        setResult(RESULT_OK)
                        finish()
                    }
                }
                .show()
        }
    }

    private fun requiredSetting(): Pair<Int, Intent>? = when {
        !isCheckinEnabled() ->
            R.string.auth_action_step_enable_checkin to Intent(ACTION_CHECKIN).setPackage(packageName)
        !isGcmEnabled() ->
            R.string.auth_action_step_enable_gcm to Intent(ACTION_GCM).setPackage(packageName)
        !isAppGcmAllowed(SupervisionActivity.SUPERVISION_PACKAGE) ->
            R.string.allow to Intent(this, AskPushPermission::class.java).apply {
                putExtra(AskPushPermission.EXTRA_REQUESTED_PACKAGE, SupervisionActivity.SUPERVISION_PACKAGE)
                putExtra(AskPushPermission.EXTRA_FORCE_ASK, true)
            }
        else -> null
    }
}
