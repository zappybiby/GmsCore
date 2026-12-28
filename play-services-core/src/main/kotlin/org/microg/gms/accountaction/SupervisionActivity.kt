/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.decodeHex
import org.microg.gms.common.FAMILY_LINK_SUPERVISOR
import java.io.IOException

/** Recovery for accounts that were already on the device when Google required supervision. */
class SupervisionActivity : AppCompatActivity() {
    private val account by lazy { IntentCompat.getParcelableExtra(intent, EXTRA_ACCOUNT, Account::class.java) }
    private val response by lazy {
        IntentCompat.getParcelableExtra(intent, AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, AccountAuthenticatorResponse::class.java)
    }
    private var session: SupervisionTokenProvider.Session? = null
    private var failure = 0
    private var verifying = false
    private var clientRejected = false

    private val setup = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        clientRejected = session?.clientRejected == true
        val account = account
        if (it.resultCode != RESULT_OK || account == null) {
            finish()
        } else {
            verify(account)
        }
    }

    private fun verify(account: Account) {
        if (session == null && !beginSession(account)) return showFailure(R.string.auth_supervision_incomplete)
        val verifyingSession = session ?: return
        verifyingSession.onSetupResult()
        verifying = true
        lifecycleScope.launch {
            // The activity result alone does not mean that Google accepted the device.
            val verified = withContext(Dispatchers.IO) {
                try {
                    verifyingSession.verify(this@SupervisionActivity) != null
                } catch (_: IOException) {
                    false
                }
            }
            verifying = false
            clientRejected = clientRejected || verifyingSession.clientRejected
            closeSession()
            if (isFinishing) return@launch
            if (verified) {
                cancelAccountNotificationChannel(account)
                setResult(RESULT_OK)
                // Ask Android to repeat the original request with the original caller's permissions.
                response?.onResult(Bundle().apply { putBoolean("retry", true) })
                super.finish()
            } else {
                showFailure(if (clientRejected) R.string.auth_supervision_client_rejected else R.string.auth_supervision_incomplete)
            }
        }
    }

    private fun beginSession(account: Account): Boolean {
        val token = AccountManager.get(this).getPassword(account) ?: return false
        val next = SupervisionTokenProvider.Session(account, token)
        if (!next.begin()) return false
        session = next
        return true
    }

    private fun closeSession() {
        session?.close()
        session = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("waiting", session != null)
        outState.putBoolean("verifying", verifying)
        outState.putBoolean("clientRejected", clientRejected)
        outState.putInt("failure", failure)
    }

    override fun onDestroy() {
        closeSession()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = account ?: return finish()
        clientRejected = savedInstanceState?.getBoolean("clientRejected") == true
        val message = savedInstanceState?.getInt("failure") ?: 0
        if (message != 0) return showFailure(message)
        if (savedInstanceState?.getBoolean("verifying") == true) return verify(account)
        if (getSetupIntent(this, account, false) == null) {
            showFailure(R.string.auth_supervision_unavailable)
            return
        }
        if (!AccountManager.get(this).getAccountsByType(account.type).contentEquals(arrayOf(account))) {
            return showFailure(R.string.auth_supervision_single_account)
        }
        if (savedInstanceState?.getBoolean("waiting") == true) {
            if (!beginSession(account)) showFailure(R.string.auth_supervision_incomplete)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.auth_supervision_title)
            .setMessage(getString(R.string.auth_supervision_message, account.name))
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .setPositiveButton(R.string.auth_supervision_setup) { _, _ ->
                val target = getSetupIntent(this, account, false)
                if (target == null || !beginSession(account)) {
                    showFailure(R.string.auth_supervision_unavailable)
                    return@setPositiveButton
                }
                try {
                    setup.launch(target)
                } catch (_: ActivityNotFoundException) {
                    showFailure(R.string.auth_supervision_unavailable)
                } catch (_: SecurityException) {
                    showFailure(R.string.auth_supervision_unavailable)
                }
            }.show()
    }

    private fun showFailure(message: Int) {
        closeSession()
        failure = message
        AlertDialog.Builder(this)
            .setTitle(R.string.auth_supervision_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun finish() {
        closeSession()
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
            SDK_INT >= 28 && account.type == "com.google" && context.packageName == "com.google.android.gms"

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
