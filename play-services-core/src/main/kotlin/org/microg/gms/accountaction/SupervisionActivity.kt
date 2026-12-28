/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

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

/** Resolve a token request for an account that is already on the device. */
class SupervisionActivity : AppCompatActivity() {
    private val setup = SupervisionSetup(this)
    private val response by lazy {
        IntentCompat.getParcelableExtra(intent, AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, AccountAuthenticatorResponse::class.java)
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
                setup.start(account, null, account, {
                    cancelAccountNotificationChannel(account)
                    // Android retries with the original caller's permissions.
                    response?.onResult(Bundle().apply { putBoolean("retry", true) })
                    setResult(RESULT_OK)
                    super.finish()
                }, ::finish)
            }.show()
    }

    override fun finish() {
        if (!isFinishing) response?.onError(AccountManager.ERROR_CODE_CANCELED, "Supervision setup canceled")
        super.finish()
    }

    companion object {
        private const val EXTRA_ACCOUNT = "account"
        private const val ACTION_HANDLE_MANAGED = "com.google.android.gms.auth.account.HANDLE_MANAGED"
        @JvmField
        val SUPERVISION_PACKAGE = FAMILY_LINK_SUPERVISOR.packageName
        private const val FLOW_ADD_ACCOUNT = 0
        private const val FLOW_GET_TOKEN = 1
        private val profileOwner = ComponentName(SUPERVISION_PACKAGE, "com.google.android.gms.kids.account.receiver.ProfileOwnerReceiver")
        private val userQueryPermissions = listOf(
            "android.permission.MANAGE_USERS",
            "android.permission.CREATE_USERS",
            "android.permission.QUERY_USERS"
        )

        @JvmStatic
        fun createIntent(context: Context, account: Account) =
            Intent(context, SupervisionActivity::class.java).putExtra(EXTRA_ACCOUNT, account)

        @JvmStatic
        fun isSupervisor(context: Context, packageName: String?) =
            SDK_INT >= 28 && packageName == SUPERVISION_PACKAGE &&
                context.packageManager.hasSigningCertificate(SUPERVISION_PACKAGE, FAMILY_LINK_SUPERVISOR.certHash.decodeHex().toByteArray(), PackageManager.CERT_INPUT_SHA256)

        @JvmStatic
        fun isSupervisorUid(context: Context, uid: Int) = SDK_INT >= 28 &&
            context.packageManager.getPackagesForUid(uid)?.contains(SUPERVISION_PACKAGE) == true

        @JvmStatic
        fun isProfileOwner(context: Context): Boolean {
            if (SDK_INT < 28) return false
            val policy = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            return isSupervisor(context, SUPERVISION_PACKAGE) && policy.isProfileOwnerApp(SUPERVISION_PACKAGE) && policy.isAdminActive(profileOwner)
        }

        private fun canManageProfile(context: Context): Boolean {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_DEVICE_ADMIN)) return false
            val receiver = try {
                context.packageManager.getReceiverInfo(profileOwner, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return false
            }
            if (!receiver.enabled || receiver.permission != android.Manifest.permission.BIND_DEVICE_ADMIN) return false
            if (isProfileOwner(context)) return true
            if (Settings.Secure.getInt(context.contentResolver, "user_setup_complete", 0) == 0) return true

            // After device setup Android Settings only accepts a system-designated supervisor.
            fun config(name: String): String {
                val id = context.resources.getIdentifier(name, "string", "android")
                return if (id == 0) "" else context.getString(id)
            }
            return config("config_systemSupervision") == SUPERVISION_PACKAGE ||
                ComponentName.unflattenFromString(config("config_defaultSupervisionProfileOwnerComponent")) == profileOwner
        }

        @JvmStatic
        fun isSystemAccount(context: Context, account: Account) =
            SDK_INT >= 28 && account.type == AuthConstants.DEFAULT_ACCOUNT_TYPE && context.packageName == Constants.GMS_PACKAGE_NAME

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
            if (pm.checkPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS, handler.packageName) != PackageManager.PERMISSION_GRANTED) return null
            // On Android 14+ the setup activity calls UserManager.isMainUser() before displaying its UI.
            if (SDK_INT >= 34 && userQueryPermissions.none {
                    pm.checkPermission(it, handler.packageName) == PackageManager.PERMISSION_GRANTED
                }) return null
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

/** Both adding an account and recovering a rejected token require the same parent review. */
class SupervisionSetup(private val activity: AppCompatActivity) : DefaultLifecycleObserver {
    private var session: SupervisionTokenProvider.Session? = null
    private var pending: PendingSupervision? = null
    private var onConfirmed: ((SupervisionTokenProvider.Confirmation) -> Unit)? = null
    private var onCanceled: Runnable? = null

    private val setup = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val current = session ?: return@registerForActivityResult activity.finish()
        if (it.resultCode != Activity.RESULT_OK) return@registerForActivityResult cancel()
        current.onSetupResult()
        verify(current)
    }

    fun start(account: Account, login: AuthResponse?, existing: Account?, onSuccess: Runnable, onCancel: Runnable) {
        if (activity.isFinishing || activity.isDestroyed || onCanceled != null) return
        onCanceled = onCancel
        if (SDK_INT < 28) return fail(R.string.auth_supervision_unavailable)
        val target = SupervisionActivity.getSetupIntent(activity, account, login != null)
            ?: return fail(R.string.auth_supervision_unavailable)
        val manager = AccountManager.get(activity)
        val accounts = manager.getAccountsByType(account.type)
        if (accounts.any { it != account || it != existing }) return fail(R.string.auth_supervision_single_account)
        val token = if (login == null) manager.getPassword(account) else login.token
        if (token.isNullOrEmpty()) return fail(R.string.auth_supervision_incomplete)

        val current = SupervisionTokenProvider.Session(account, token)
        if (!current.begin()) return fail(R.string.auth_supervision_incomplete)
        session = current
        activity.lifecycle.addObserver(this)
        if (login != null && existing != account) {
            val entry = PendingSupervision(manager, account)
            if (login.accountId.isNullOrEmpty() || !login.hasSupervisionService() ||
                !entry.begin(login.services, login.accountId)) return fail(R.string.auth_supervision_incomplete)
            pending = entry
        }
        onConfirmed = confirm@{ result ->
            if (manager.getAccountsByType(account.type).singleOrNull() != account || !SupervisionActivity.isProfileOwner(activity))
                return@confirm fail(R.string.auth_supervision_incomplete)
            val entry = pending
            if (entry != null) {
                if (!entry.finish(token)) return@confirm fail(R.string.auth_supervision_incomplete)
                pending = null
            } else if (login != null) {
                manager.setPassword(account, token)
            }
            close()
            onCanceled = null
            if (login != null && result.profile != null) {
                AuthManager(activity, account.name, Constants.GMS_PACKAGE_NAME, PeopleManager.USERINFO_SCOPE).storeResponse(result.profile)
            }
            onSuccess.run()
        }
        try {
            setup.launch(target)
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
        if (SDK_INT >= 22) pending?.cancel()
        pending = null
        onConfirmed = null
    }

    override fun onDestroy(owner: LifecycleOwner) = close()

    companion object {
        private fun AuthResponse.hasSupervisionService() = services?.split(',')?.contains("usm") == true

        @JvmStatic
        fun isRequired(context: Context, account: Account, login: AuthResponse): Boolean {
            if (isSupervisionRequired(login.dmStatus, login.dmReason)) return true
            if (!login.hasSupervisionService() || login.token.isNullOrEmpty()) return false
            // The service alone does not mean Google requires enrollment on this device.
            return try {
                AuthManager.requestLoginProfile(context, account, login.token)
                false
            } catch (e: IOException) {
                e is NotOkayException && isSupervisionRequired(e.message)
            }
        }
    }
}
