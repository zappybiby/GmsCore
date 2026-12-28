/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE
import android.accounts.AccountManager.PACKAGE_NAME_KEY_LEGACY_VISIBLE
import android.accounts.AccountManager.VISIBILITY_UNDEFINED
import android.accounts.AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE
import android.accounts.AccountManager.VISIBILITY_VISIBLE
import android.os.Bundle
import androidx.annotation.RequiresApi
import org.microg.gms.auth.AuthConstants
import java.util.UUID

/**
 * Family Link checks for the service_usm feature through [AccountManager] during setup.
 * Make the account visible to the supervisor before saving the login token.
 */
class PendingSupervision(private val manager: AccountManager, private val account: Account) {
    // A late callback must not modify a newer account with the same name.
    private val setupId = UUID.randomUUID().toString()

    @RequiresApi(26)
    fun begin(services: String, accountId: String): Boolean {
        val data = Bundle().apply {
            putString(KEY_PENDING, setupId)
            putString("services", services)
            putString("GoogleUserId", accountId)
        }
        val visibility = mapOf(
            PACKAGE_NAME_KEY_LEGACY_VISIBLE to VISIBILITY_USER_MANAGED_NOT_VISIBLE,
            PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE to VISIBILITY_USER_MANAGED_NOT_VISIBLE,
            SupervisionActivity.SUPERVISION_PACKAGE to VISIBILITY_VISIBLE
        )
        return manager.addAccountExplicitly(account, null, data, visibility)
    }

    @RequiresApi(26)
    @Synchronized
    fun finish(token: String): Boolean {
        if (manager.getUserData(account, KEY_PENDING) != setupId || manager.getPassword(account) != null) return false
        manager.setPassword(account, token)
        complete(manager, account)
        return true
    }

    @RequiresApi(22)
    @Synchronized
    fun cancel() {
        if (manager.getUserData(account, KEY_PENDING) == setupId && manager.getPassword(account) == null) {
            manager.removeAccountExplicitly(account)
        }
    }

    companion object {
        private const val KEY_PENDING = "pendingSupervision"

        @RequiresApi(26)
        private fun complete(manager: AccountManager, account: Account) {
            manager.setAccountVisibility(account, PACKAGE_NAME_KEY_LEGACY_VISIBLE, VISIBILITY_UNDEFINED)
            manager.setAccountVisibility(account, PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE, VISIBILITY_UNDEFINED)
            // Clear the marker last so the next login can finish restoring visibility after a process restart.
            manager.setUserData(account, KEY_PENDING, null)
        }

        @RequiresApi(26)
        @JvmStatic
        fun removeInterrupted(manager: AccountManager) {
            for (account in manager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
                if (!isPending(manager, account) || SupervisionTokenProvider.isActive(account)) continue
                if (manager.getPassword(account) == null) {
                    manager.removeAccountExplicitly(account)
                } else {
                    complete(manager, account)
                }
            }
        }

        @JvmStatic
        fun isPending(manager: AccountManager, account: Account): Boolean =
            account.type == AuthConstants.DEFAULT_ACCOUNT_TYPE && manager.getUserData(account, KEY_PENDING) != null
    }
}
