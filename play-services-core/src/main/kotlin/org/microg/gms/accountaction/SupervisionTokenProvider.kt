/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManager.KEY_AUTHTOKEN
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthManagerServiceImpl.KEY_ERROR
import org.microg.gms.auth.AuthResponse
import org.microg.gms.common.NotOkayException
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

/**
 * GetToken runs in a different process from LoginActivity. Request setup tokens here
 * so the login credential stays in the UI process until Family Link returns.
 */
class SupervisionTokenProvider : ContentProvider() {
    class Session(val account: Account, private val credential: String) : AutoCloseable {
        private val reference = WeakReference(this)

        @Volatile
        private var approved = false

        @Synchronized
        fun begin(): Boolean {
            val previous = activeSession.get()
            return reference.get() != null && previous?.get() == null && activeSession.compareAndSet(previous, reference)
        }

        internal fun request(context: Context, scope: String): AuthResponse? {
            val result = AuthManager.requestSupervisionToken(context, account, credential, scope)
            if (requiresProfileOwner(scope) && !SupervisionActivity.isProfileOwner(context)) return null

            // A request can still be in flight when Family Link returns and LoginActivity saves the account.
            if (activeSession.get()?.get() !== this &&
                (!approved || AccountManager.get(context).getPassword(account) != credential)
            ) {
                return null
            }
            return result
        }

        @Synchronized
        fun finish() {
            if (reference.get() == null) return
            approved = true
            close()
        }

        @Synchronized
        override fun close() {
            activeSession.compareAndSet(reference, null)
            reference.clear()
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Process.myUid() || !isSetupScope(method)) return null
        val session = activeSession.get()?.get() ?: return null
        if (arg != session.account.name) return null
        val context = context ?: return null
        if (requiresProfileOwner(method) && !SupervisionActivity.isProfileOwner(context)) return null
        return try {
            val response = session.request(context, method) ?: return bundleOf(KEY_ERROR to "UserCancel")
            if (response.auth.isNullOrEmpty()) return bundleOf(KEY_ERROR to "NeedPermission")
            bundleOf(
                KEY_ERROR to "OK",
                KEY_AUTHTOKEN to response.auth,
                "expiry" to response.expiry,
                "grantedScopes" to response.grantedScopes
            )
        } catch (e: NotOkayException) {
            val error = e.message?.authErrorField("Error")?.takeIf(errorName::matches) ?: "NetworkError"
            Log.w(TAG, "Family Link token request failed: $error")
            bundleOf(KEY_ERROR to error)
        } catch (_: IOException) {
            Log.w(TAG, "Unable to request a Family Link token")
            bundleOf(KEY_ERROR to "NetworkError")
        }
    }

    override fun onCreate() = true
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        private const val TAG = "GmsSupervision"
        const val BOOTSTRAP = "oauth2:https://www.googleapis.com/auth/kid.management.bootstrap"
        const val ACCOUNT_CHECK = "oauth2:https://www.googleapis.com/auth/kid.management"
        const val POLICY = "$ACCOUNT_CHECK https://www.googleapis.com/auth/kid.family"
        const val MANAGEMENT = "$POLICY https://www.googleapis.com/auth/kid.management.bootstrap"
        const val FAMILY_LOGIN = "weblogin:url=https://families.google.com&url=https://families.youtube.com"

        private val activeSession = AtomicReference<WeakReference<Session>?>()
        private val errorName = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")

        @JvmStatic
        fun isSetupScope(scope: String): Boolean =
            scope == BOOTSTRAP || scope == FAMILY_LOGIN || requiresProfileOwner(scope)

        @JvmStatic
        fun requiresProfileOwner(scope: String): Boolean =
            scope == POLICY || scope == MANAGEMENT || scope == ACCOUNT_CHECK

        internal fun isActive(account: Account): Boolean = activeSession.get()?.get()?.account == account

        @JvmStatic
        fun request(context: Context, account: Account, scope: String): Bundle? {
            val uri = "content://${context.packageName}.auth.supervision".toUri()
            return context.contentResolver.call(uri, scope, account.name, null)
        }
    }
}
