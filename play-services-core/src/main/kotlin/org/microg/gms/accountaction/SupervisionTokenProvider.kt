/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.accounts.AccountManager.KEY_AUTHTOKEN
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.core.os.bundleOf
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthManagerServiceImpl.KEY_ERROR
import org.microg.gms.auth.AuthResponse
import org.microg.gms.common.NotOkayException
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** GetToken runs in another process. Only the UI process holds the pending login credential. */
class SupervisionTokenProvider : ContentProvider() {
    class Confirmation(val profile: AuthResponse?)

    class Session(val account: Account, private val credential: String) : AutoCloseable {
        private val reference = WeakReference(this)
        private val closed = CountDownLatch(1)
        private val policyGranted = CountDownLatch(1)
        @Volatile private var reviewed = false
        @Volatile var clientRejected = false
            internal set

        @Synchronized
        fun begin(): Boolean {
            val previous = active.get()
            return closed.count != 0L && previous?.get() == null && active.compareAndSet(previous, reference)
        }

        fun onSetupResult() {
            reviewed = true
        }

        internal fun request(context: Context, scope: String): AuthResponse? {
            // Google can issue kid.management before the parent has even seen the review screen.
            val policyAfterReview = reviewed && scope == POLICY
            val result = AuthManager.requestSupervisionToken(context, account, credential, scope)
            if (active.get()?.get() !== this || (requiresProfileOwner(scope) && !SupervisionActivity.isProfileOwner(context))) return null
            if (policyAfterReview && !result.auth.isNullOrEmpty() &&
                result.grantedScopes?.removePrefix("oauth2:")?.split(' ')?.toSet() == policyScopes) {
                policyGranted.countDown()
            }
            return result
        }

        private fun canFinish(context: Context) =
            active.get()?.get() === this && !clientRejected && SupervisionActivity.isProfileOwner(context)

        // FINISH_DEVICE_SETUP can still be running when the supervisor's activity returns.
        // Retry only the specific enrollment response, keeping the supervisor connected until then.
        @Throws(IOException::class)
        fun verify(context: Context): Confirmation? {
            if (!reviewed || !canFinish(context)) return null
            for (delay in longArrayOf(0, 1, 2, 4, 8, 15)) {
                try {
                    if (closed.await(delay, TimeUnit.SECONDS)) return null
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
                try {
                    val profile = AuthManager.requestLoginProfile(context, account, credential)
                    if (!canFinish(context) || profile.auth.isNullOrEmpty()) return null
                    Log.i(TAG, "Google issued a fresh profile token after Family Link setup")
                    return Confirmation(profile)
                } catch (e: NotOkayException) {
                    // A build without an OAuth registration cannot fetch the optional user profile.
                    // In that case require a new grant for both policy scopes to the signed profile owner.
                    if (e.field("Error") == "UNREGISTERED_ON_API_CONSOLE") {
                        Log.i(TAG, "The local profile client is unregistered, waiting for the supervisor's policy grant")
                        try {
                            if (policyGranted.await(15, TimeUnit.SECONDS) && canFinish(context)) {
                                Log.i(TAG, "Google granted the supervisor's policy scopes after review")
                                return Confirmation(null)
                            }
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        return null
                    }
                    if (!isSupervisionRequired(e.message) || clientRejected) {
                        Log.w(TAG, "Profile verification failed: ${e.field("Error")}, ${e.field("ErrorCode")}")
                        throw e
                    }
                    Log.i(TAG, "Google still requires Family Link supervision")
                }
            }
            return null
        }

        @Synchronized
        override fun close() {
            active.compareAndSet(reference, null)
            closed.countDown()
            policyGranted.countDown()
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Process.myUid() || !isSetupScope(method)) return null
        val session = active.get()?.get() ?: return null
        if (arg != session.account.name) return null
        val purpose = when (method) {
            BOOTSTRAP -> "bootstrap"
            MANAGEMENT, ACCOUNT_CHECK, POLICY -> {
                if (!SupervisionActivity.isProfileOwner(requireNotNull(context))) return null
                when (method) {
                    POLICY -> "policy"
                    MANAGEMENT -> "device management"
                    else -> "account check"
                }
            }
            else -> "web login"
        }
        return try {
            val response = session.request(requireNotNull(context), method) ?: return null
            if (response.auth.isNullOrEmpty()) return bundleOf(KEY_ERROR to "NeedPermission")
            Log.i(TAG, "Google issued a Family Link $purpose token")
            bundleOf(KEY_ERROR to "OK", KEY_AUTHTOKEN to response.auth, "expiry" to response.expiry,
                "grantedScopes" to response.grantedScopes)
        } catch (e: NotOkayException) {
            val error = e.field("Error") ?: "NetworkError"
            if (error == "UNREGISTERED_ON_API_CONSOLE") session.clientRejected = true
            Log.w(TAG, "Family Link $purpose failed: $error")
            bundleOf(KEY_ERROR to error)
        } catch (_: IOException) {
            Log.w(TAG, "Unable to request a Family Link $purpose token")
            bundleOf(KEY_ERROR to "NetworkError")
        }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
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
        private val policyScopes = POLICY.removePrefix("oauth2:").split(' ').toSet()
        private val active = AtomicReference<WeakReference<Session>?>()

        private val errorName = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")

        private fun NotOkayException.field(key: String) =
            message?.authErrorField(key)?.takeIf(errorName::matches)

        @JvmStatic
        fun isSetupScope(scope: String): Boolean = scope == BOOTSTRAP || scope == FAMILY_LOGIN || requiresProfileOwner(scope)

        @JvmStatic
        fun requiresProfileOwner(scope: String): Boolean = scope == POLICY || scope == MANAGEMENT || scope == ACCOUNT_CHECK

        internal fun isActive(account: Account) = active.get()?.get()?.account == account

        @JvmStatic
        fun request(context: Context, account: Account, scope: String): Bundle? {
            val uri = Uri.parse("content://${context.packageName}.auth.supervision")
            return context.contentResolver.call(uri, scope, account.name, null)
        }
    }
}
