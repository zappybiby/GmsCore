/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.Manifest
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.decodeHex
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthResponse
import org.microg.gms.common.Constants
import org.microg.gms.common.FAMILY_LINK_SUPERVISOR
import org.microg.gms.common.NotOkayException
import org.microg.gms.people.PeopleManager
import org.microg.gms.ui.buildAlertDialog
import java.io.IOException

class SupervisionActivity : AppCompatActivity() {
    private val setup = SupervisionSetup(this)
    private val response by lazy {
        IntentCompat.getParcelableExtra(
            intent,
            AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE,
            AccountAuthenticatorResponse::class.java
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val account = IntentCompat.getParcelableExtra(intent, EXTRA_ACCOUNT, Account::class.java) ?: return finish()
        response?.onRequestContinued()

        buildAlertDialog()
            .setIcon(R.drawable.ic_manage_accounts)
            .setTitle(R.string.auth_supervision_title)
            .setMessage(getString(R.string.auth_supervision_message, account.name))
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .setPositiveButton(R.string.auth_supervision_setup) { _, _ ->
                setup.start(
                    account,
                    login = null,
                    existing = account,
                    onSuccess = {
                        cancelAccountNotificationChannel(account)
                        // Let AccountManager retry the request with the original caller's permissions.
                        response?.onResult(Bundle().apply { putBoolean("retry", true) })
                        setResult(RESULT_OK)
                        super.finish()
                    },
                    onCancel = ::finish
                )
            }
            .show()
    }

    override fun finish() {
        if (!isFinishing) response?.onError(AccountManager.ERROR_CODE_CANCELED, "Supervision setup canceled")
        super.finish()
    }

    companion object {
        private const val EXTRA_ACCOUNT = "account"
        private const val ACTION_HANDLE_MANAGED = "com.google.android.gms.auth.account.HANDLE_MANAGED"
        private const val FLOW_ADD_ACCOUNT = 0
        private const val FLOW_GET_TOKEN = 1

        @JvmField
        val SUPERVISION_PACKAGE = FAMILY_LINK_SUPERVISOR.packageName

        private val profileOwnerReceiver = ComponentName(
            SUPERVISION_PACKAGE, "com.google.android.gms.kids.account.receiver.ProfileOwnerReceiver"
        )
        private val userQueryPermissions = listOf(
            "android.permission.MANAGE_USERS",
            "android.permission.CREATE_USERS",
            "android.permission.QUERY_USERS"
        )

        @JvmStatic
        fun createIntent(context: Context, account: Account) =
            Intent(context, SupervisionActivity::class.java).putExtra(EXTRA_ACCOUNT, account)

        @JvmStatic
        fun isSupervisor(context: Context, packageName: String?): Boolean =
            SDK_INT >= 28 && packageName == SUPERVISION_PACKAGE && context.packageManager.hasSigningCertificate(
                SUPERVISION_PACKAGE,
                FAMILY_LINK_SUPERVISOR.certHash.decodeHex().toByteArray(),
                PackageManager.CERT_INPUT_SHA256
            )

        @JvmStatic
        fun isSupervisorUid(context: Context, uid: Int): Boolean =
            SDK_INT >= 28 && context.packageManager.getPackagesForUid(uid)?.contains(SUPERVISION_PACKAGE) == true

        @JvmStatic
        fun isProfileOwner(context: Context): Boolean {
            if (SDK_INT < 28) return false
            val policy = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            return isSupervisor(context, SUPERVISION_PACKAGE) &&
                    policy.isProfileOwnerApp(SUPERVISION_PACKAGE) &&
                    policy.isAdminActive(profileOwnerReceiver)
        }

        private fun canManageProfile(context: Context): Boolean {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_DEVICE_ADMIN)) return false
            val receiver = try {
                context.packageManager.getReceiverInfo(profileOwnerReceiver, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return false
            }
            if (!receiver.enabled || receiver.permission != Manifest.permission.BIND_DEVICE_ADMIN) return false
            if (isProfileOwner(context)) return true
            if (Settings.Secure.getInt(context.contentResolver, "user_setup_complete", 0) == 0) return true

            // After device setup, Settings only accepts the supervisor configured by the system.
            // Neither configuration string has a public resource ID.
            fun getSystemString(name: String): String {
                val id = context.resources.getIdentifier(name, "string", "android")
                return if (id == 0) "" else context.getString(id)
            }

            return getSystemString("config_systemSupervision") == SUPERVISION_PACKAGE ||
                    ComponentName.unflattenFromString(
                        getSystemString("config_defaultSupervisionProfileOwnerComponent")
                    ) == profileOwnerReceiver
        }

        @JvmStatic
        fun isSystemAccount(context: Context, account: Account): Boolean =
            SDK_INT >= 28 && account.type == AuthConstants.DEFAULT_ACCOUNT_TYPE &&
                    context.packageName == Constants.GMS_PACKAGE_NAME

        @JvmStatic
        fun getSetupIntent(context: Context, account: Account, addingAccount: Boolean): Intent? {
            if (!isSystemAccount(context, account)) return null
            val pm = context.packageManager
            val intent = Intent(ACTION_HANDLE_MANAGED).setPackage(SUPERVISION_PACKAGE)
            val handler = pm.queryIntentActivities(intent, PackageManager.GET_META_DATA)
                .mapNotNull { it.activityInfo }
                .firstOrNull {
                    it.packageName == SUPERVISION_PACKAGE && it.exported && it.enabled && it.applicationInfo.enabled &&
                        it.metaData?.getString("handle.managed.account.category") == "kids"
                } ?: return null
            if (!isSupervisor(context, handler.packageName) || !canManageProfile(context)) return null
            if (pm.checkPermission(Manifest.permission.WRITE_SECURE_SETTINGS, handler.packageName) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return null
            }
            // On Android 14 and later, Family Link calls UserManager.isMainUser() before showing setup.
            if (SDK_INT >= 34 &&
                userQueryPermissions.none {
                    pm.checkPermission(it, handler.packageName) == PackageManager.PERMISSION_GRANTED
                }
            ) {
                return null
            }

            return intent.setClassName(handler.packageName, handler.name)
                .putExtra(EXTRA_ACCOUNT, account)
                .putExtra("is_setup_wizard", false)
                .putExtra("is_unicorn_account", true)
                .putExtra("flow", if (addingAccount) FLOW_ADD_ACCOUNT else FLOW_GET_TOKEN)
                .putExtra("ui_parameters", Bundle.EMPTY)
                .putExtra("options", Bundle.EMPTY)
        }
    }
}

/** Starts Family Link setup from either sign-in or a token request for an existing account. */
class SupervisionSetup(private val activity: AppCompatActivity) : DefaultLifecycleObserver {
    private var session: SupervisionTokenProvider.Session? = null
    private var pendingAccount: PendingSupervision? = null
    private var onConfirmed: ((SupervisionTokenProvider.Confirmation) -> Unit)? = null
    private var onCanceled: Runnable? = null

    private val setupLauncher =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val current = session ?: return@registerForActivityResult activity.finish()
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult cancel()
            current.onSetupResult()
            verify(current)
        }

    fun start(account: Account, login: AuthResponse?, existing: Account?, onSuccess: Runnable, onCancel: Runnable) {
        if (activity.isFinishing || activity.isDestroyed || onCanceled != null) return
        onCanceled = onCancel

        if (SDK_INT < 28) return fail(R.string.auth_supervision_unavailable)
        val setupIntent = SupervisionActivity.getSetupIntent(activity, account, addingAccount = login != null)
            ?: return fail(R.string.auth_supervision_unavailable)

        val accountManager = AccountManager.get(activity)
        val accounts = accountManager.getAccountsByType(account.type)
        if (accounts.any { it != account || it != existing }) return fail(R.string.auth_supervision_single_account)
        val token = if (login == null) accountManager.getPassword(account) else login.token
        if (token.isNullOrEmpty()) return fail(R.string.auth_supervision_incomplete)

        val current = SupervisionTokenProvider.Session(account, token)
        if (!current.begin()) return fail(R.string.auth_supervision_incomplete)
        session = current
        activity.lifecycle.addObserver(this)

        if (login != null && existing != account) {
            val pending = PendingSupervision(accountManager, account)
            if (login.accountId.isNullOrEmpty() || !login.hasSupervisionService() ||
                !pending.begin(login.services, login.accountId)
            ) {
                return fail(R.string.auth_supervision_incomplete)
            }
            pendingAccount = pending
        }

        onConfirmed = confirm@{ result ->
            if (accountManager.getAccountsByType(account.type).singleOrNull() != account ||
                !SupervisionActivity.isProfileOwner(activity)
            ) {
                return@confirm fail(R.string.auth_supervision_incomplete)
            }
            val pending = pendingAccount
            if (pending != null) {
                if (!pending.finish(token)) return@confirm fail(R.string.auth_supervision_incomplete)
                pendingAccount = null
            } else if (login != null) {
                accountManager.setPassword(account, token)
            }
            close()
            onCanceled = null
            if (login != null && result.profile != null) {
                AuthManager(activity, account.name, Constants.GMS_PACKAGE_NAME, PeopleManager.USERINFO_SCOPE)
                    .storeResponse(result.profile)
            }
            onSuccess.run()
        }

        try {
            setupLauncher.launch(setupIntent)
        } catch (_: ActivityNotFoundException) {
            fail(R.string.auth_supervision_unavailable)
        } catch (_: SecurityException) {
            fail(R.string.auth_supervision_unavailable)
        }
    }

    private fun verify(current: SupervisionTokenProvider.Session) {
        activity.lifecycleScope.launch {
            val confirmed = withContext(Dispatchers.IO) {
                try {
                    current.verify(activity)
                } catch (_: IOException) {
                    null
                }
            }
            if (activity.isFinishing || session !== current) return@launch
            when {
                confirmed != null -> onConfirmed?.invoke(confirmed)
                current.clientRejected -> fail(R.string.auth_supervision_client_rejected)
                else -> activity.buildAlertDialog()
                    .setTitle(R.string.auth_supervision_title)
                    .setMessage(R.string.auth_supervision_incomplete)
                    .setPositiveButton(R.string.family_management_retry) { _, _ -> verify(current) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> cancel() }
                    .setOnCancelListener { cancel() }
                    .show()
            }
        }
    }

    private fun fail(message: Int) {
        close()
        activity.buildAlertDialog()
            .setTitle(R.string.auth_supervision_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .show()
    }

    private fun cancel() {
        close()
        onCanceled?.run()
        onCanceled = null
    }

    private fun close() {
        activity.lifecycle.removeObserver(this)
        session?.close()
        session = null
        if (SDK_INT >= 22) pendingAccount?.cancel()
        pendingAccount = null
        onConfirmed = null
    }

    override fun onDestroy(owner: LifecycleOwner) = close()

    companion object {
        private fun AuthResponse.hasSupervisionService(): Boolean = services?.split(',')?.contains("usm") == true

        @JvmStatic
        fun isRequired(context: Context, account: Account, login: AuthResponse): Boolean {
            if (isSupervisionRequired(login.dmStatus, login.dmReason)) return true
            if (!login.hasSupervisionService() || login.token.isNullOrEmpty()) return false

            // The usm service remains on the account even after this device has been enrolled.
            return try {
                AuthManager.requestLoginProfile(context, account, login.token)
                false
            } catch (e: IOException) {
                e is NotOkayException && isSupervisionRequired(e.message)
            }
        }
    }
}
