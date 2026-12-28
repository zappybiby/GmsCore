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

/** The supervisor looks up service_usm through AccountManager before it can start setup. */
class PendingSupervision(private val manager: AccountManager, private val account: Account) {
    private val id = UUID.randomUUID().toString()

    @RequiresApi(26)
    fun begin(services: String, accountId: String): Boolean {
        val data = Bundle().apply {
            putString(KEY_PENDING, id)
            putString("services", services)
            putString("GoogleUserId", accountId)
        }
        val visibility = mapOf(
            PACKAGE_NAME_KEY_LEGACY_VISIBLE to VISIBILITY_USER_MANAGED_NOT_VISIBLE,
            PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE to VISIBILITY_USER_MANAGED_NOT_VISIBLE,
            SupervisionActivity.SUPERVISION_PACKAGE to VISIBILITY_VISIBLE
        )
        // Only expose the account identity. Keep all credentials out of this temporary entry.
        return manager.addAccountExplicitly(account, null, data, visibility)
    }

    @RequiresApi(26)
    @Synchronized
    fun finish(token: String): Boolean {
        if (manager.getUserData(account, KEY_PENDING) != id || manager.getPassword(account) != null) return false
        manager.setPassword(account, token)
        complete(manager, account)
        return true
    }

    @RequiresApi(22)
    @Synchronized
    fun cancel() {
        if (manager.getUserData(account, KEY_PENDING) == id && manager.getPassword(account) == null) {
            manager.removeAccountExplicitly(account)
        }
    }

    companion object {
        private const val KEY_PENDING = "pendingSupervision"

        // Clear the marker last so an interrupted commit can restore normal visibility on the next login.
        @RequiresApi(26)
        private fun complete(manager: AccountManager, account: Account) {
            manager.setAccountVisibility(account, PACKAGE_NAME_KEY_LEGACY_VISIBLE, VISIBILITY_UNDEFINED)
            manager.setAccountVisibility(account, PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE, VISIBILITY_UNDEFINED)
            manager.setUserData(account, KEY_PENDING, null)
        }

        // LoginActivity is singleTask. A previous UI process cannot resume without its in-memory credential.
        @RequiresApi(26)
        @JvmStatic
        fun removeInterrupted(manager: AccountManager) {
            for (account in manager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
                if (!isPending(manager, account)) continue
                if (manager.getPassword(account) == null) manager.removeAccountExplicitly(account)
                else complete(manager, account)
            }
        }

        @JvmStatic
        fun isPending(manager: AccountManager, account: Account): Boolean =
            account.type == AuthConstants.DEFAULT_ACCOUNT_TYPE && manager.getUserData(account, KEY_PENDING) != null
    }
}
