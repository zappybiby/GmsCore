/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.signin

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.Dialog
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.getSystemService
import androidx.core.os.BundleCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import com.google.android.gms.auth.api.identity.BeginSignInRequest
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.AccountUtils
import org.microg.gms.people.PeopleManager
import org.microg.gms.utils.getApplicationLabel

class AssistedSignInFragment : BottomSheetDialogFragment() {

    companion object {
        const val TAG = "AssistedSignInFragment"
        internal const val EXTRA_FROM_CREDENTIAL_MANAGER = "fromCredentialManager"
        internal const val EXTRA_OFFER_PASSKEY = "offerPasskey"
        internal const val RESULT_USE_PASSKEY = Activity.RESULT_FIRST_USER
        private const val KEY_PACKAGE_NAME = "clientPackageName"
        private const val KEY_GOOGLE_SIGN_IN_OPTIONS = "googleSignInOptions"
        private const val KEY_BEGIN_SIGN_IN_REQUEST = "beginSignInRequest"

        fun newInstance(clientPackageName: String, options: GoogleSignInOptions, request: BeginSignInRequest): AssistedSignInFragment {
            val fragment = AssistedSignInFragment()
            val args = Bundle().apply {
                putString(KEY_PACKAGE_NAME, clientPackageName)
                putParcelable(KEY_GOOGLE_SIGN_IN_OPTIONS, options)
                putParcelable(KEY_BEGIN_SIGN_IN_REQUEST, request)
            }
            fragment.arguments = args
            return fragment
        }
    }

    private data class AccountOption(val account: Account, val isAuthorized: Boolean?)

    private lateinit var clientPackageName: String
    private lateinit var options: GoogleSignInOptions
    private lateinit var beginSignInRequest: BeginSignInRequest
    private lateinit var accountManager: AccountManager
    private val fromCredentialManager: Boolean
        get() = requireActivity().intent.getBooleanExtra(EXTRA_FROM_CREDENTIAL_MANAGER, false)

    private var cancelBtn: ImageView? = null
    private var passkeyButton: MaterialButton? = null
    private var container: FrameLayout? = null
    private var accountsJob: Job? = null
    private var loginJob: Job? = null
    private var isSigningIn = false
    private var accountOptions = emptyList<AccountOption>()
    private var selectedAccount: AccountOption? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate start")
        val args = arguments ?: return errorResult()
        clientPackageName = args.getString(KEY_PACKAGE_NAME) ?: return errorResult()
        options = BundleCompat.getParcelable(args, KEY_GOOGLE_SIGN_IN_OPTIONS, GoogleSignInOptions::class.java)
            ?: return errorResult()
        beginSignInRequest = BundleCompat.getParcelable(args, KEY_BEGIN_SIGN_IN_REQUEST, BeginSignInRequest::class.java)
            ?: return errorResult()
        accountManager = activity?.getSystemService<AccountManager>() ?: return errorResult()
    }

    fun initView() {
        if (isSigningIn) return
        accountsJob?.cancel()
        accountsJob = lifecycleScope.launch {
            runCatching {
                val accounts = accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
                val authorizedOnly = beginSignInRequest.googleIdTokenRequestOptions.filterByAuthorizedAccounts()
                val requireMatch = fromCredentialManager &&
                    (authorizedOnly || beginSignInRequest.isPreferImmediatelyAvailableCredentials)
                if (accounts.isEmpty() && !requireMatch) {
                    addGoogleAccount()
                } else {
                    showAccounts(accounts, authorizedOnly)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                errorResult()
            }
        }
    }

    private fun addGoogleAccount() {
        updateButtons(visible = true)
        container?.removeAllViews()
        val chooseView = LayoutInflater.from(requireContext()).inflate(R.layout.assisted_signin_hint_login, null)
        if (passkeyButton != null) chooseView.findViewById<TextView>(R.id.add_account_title).setText(R.string.auth_sign_in)
        val addAccountBtn = chooseView.findViewById<TextView>(R.id.add_google_account_btn)
        val clientAppLabel = requireContext().packageManager.getApplicationLabel(clientPackageName)
        chooseView.findViewById<TextView>(R.id.add_account_subtitle_tv).text = String.format(
            getString(R.string.credentials_assisted_choose_account_subtitle), clientAppLabel
        )
        addAccountBtn.setOnClickListener {
            val intent = Intent(activity, LoginActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)}
            startActivity(intent)
        }
        container?.addView(chooseView)
    }

    private suspend fun checkAuthorization(account: Account): Boolean? = try {
        checkAccountAuthStatus(requireContext(), clientPackageName, options.scopes, account)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(TAG, "Failed to check Google account authorization", e)
        null
    }

    private suspend fun showAccounts(accounts: Array<Account>, authorizedOnly: Boolean) {
        // Some apps check for a returning user before anyone taps Sign in.
        // If we show the account picker before we find a match, it can flash and disappear.
        val windows = if (fromCredentialManager && authorizedOnly && passkeyButton == null) {
            listOfNotNull(activity?.window, dialog?.window)
        } else {
            emptyList()
        }
        val waitForAccounts = ViewTreeObserver.OnPreDrawListener { false }
        windows.forEach { it.decorView.viewTreeObserver.addOnPreDrawListener(waitForAccounts) }
        val checkedAccounts = try {
            accounts.map { AccountOption(it, checkAuthorization(it)) }
        } finally {
            windows.forEach { it.decorView.viewTreeObserver.removeOnPreDrawListener(waitForAccounts) }
        }
        accountOptions = if (authorizedOnly) checkedAccounts.filter { it.isAuthorized == true } else checkedAccounts
        // One Tap lets the user pick an account even if none have signed in to this app before.
        // Closing the picker here would tell the app the user canceled.
        if (!fromCredentialManager && accountOptions.isEmpty()) accountOptions = checkedAccounts
        val available = accountOptions.filter { it.isAuthorized != null }
        if (fromCredentialManager && available.isEmpty()) {
            if (passkeyButton != null) return usePasskey()
            if (checkedAccounts.any { it.isAuthorized == null }) {
                return errorResult(Status(CommonStatusCodes.INTERNAL_ERROR, "Could not check Google account authorization"))
            }
            val message = if (authorizedOnly) "No authorized Google accounts" else "No Google accounts available"
            return errorResult(Status(CommonStatusCodes.SIGN_IN_REQUIRED, message))
        }
        val single = available.singleOrNull()
        when {
            single == null -> showAccountPicker()
            beginSignInRequest.isAutoSelectEnabled && single.isAuthorized == true ->
                showSignInProgress(single) { cancelLogin(true) }
            else -> showAccountConfirmation(single)
        }
    }

    private fun showAccountPicker() {
        lifecycleScope.launch {
            updateButtons(visible = true)
            container?.removeAllViews()
            val chooseView = LayoutInflater.from(requireContext()).inflate(R.layout.assisted_signin_choose_layout, null)
            val clientAppLabel = requireContext().packageManager.getApplicationLabel(clientPackageName)
            chooseView.findViewById<TextView>(R.id.sign_multi_description).text =
                String.format(getString(R.string.credentials_assisted_choose_account_subtitle), clientAppLabel)
            val accountViews = chooseView.findViewById<LinearLayout>(R.id.sign_multi_account_container)
            val progress = chooseView.findViewById<ProgressBar>(R.id.sign_multi_progress)
            accountOptions.forEachIndexed { index, option ->
                val accountName = option.account.name
                val accountView = LayoutInflater.from(requireContext()).inflate(R.layout.assisted_signin_multi_layout, null)
                accountView.findViewById<TextView>(R.id.account_email).text = accountName
                withContext(Dispatchers.IO) {
                    PeopleManager.getDisplayName(requireContext(), accountName)
                }.let { accountView.findViewById<TextView>(R.id.account_display_name).text = it }
                withContext(Dispatchers.IO) {
                    PeopleManager.getOwnerAvatarBitmap(requireContext(), accountName, false)
                        ?: PeopleManager.getOwnerAvatarBitmap(requireContext(), accountName, true)
                }.let { accountView.findViewById<ImageView>(R.id.account_photo).setImageBitmap(it) }
                if (option.isAuthorized != null) {
                    accountView.findViewById<TextView>(R.id.account_description).text =
                        getString(R.string.credentials_assisted_signin_button_text_long)
                    accountView.setOnClickListener {
                        progress.visibility = View.VISIBLE
                        showAccountConfirmation(option)
                    }
                } else {
                    accountView.findViewById<TextView>(R.id.account_description).apply {
                        text = getString(R.string.credentials_assisted_choose_account_error_tips)
                        setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                    }
                    accountView.setOnClickListener(null)
                }
                if (index == accountOptions.lastIndex) {
                    accountView.findViewById<View>(R.id.multi_account_line).visibility = View.GONE
                }
                accountViews.addView(accountView)
            }
            container?.addView(chooseView)
        }
    }

    private fun showSignInProgress(option: AccountOption, cancelBlock: (() -> Unit)? = null) {
        val accountName = option.account.name
        lifecycleScope.launch {
            updateButtons(visible = false)
            container?.removeAllViews()
            val loadingView =
                LayoutInflater.from(requireContext()).inflate(R.layout.assisted_signin_loading_layout, null)
            loadingView.findViewById<TextView>(R.id.sign_account_email).text = accountName
            withContext(Dispatchers.IO) {
                PeopleManager.getDisplayName(requireContext(), accountName)
            }.let { loadingView.findViewById<TextView>(R.id.sign_account_display_name).text = it }
            withContext(Dispatchers.IO) {
                PeopleManager.getOwnerAvatarBitmap(requireContext(), accountName, false)
                    ?: PeopleManager.getOwnerAvatarBitmap(requireContext(), accountName, true)
            }.let { loadingView.findViewById<ImageView>(R.id.sign_account_photo).setImageBitmap(it) }
            if (cancelBlock != null) {
                loadingView.findViewById<TextView>(R.id.sign_cancel).visibility = View.VISIBLE
                loadingView.findViewById<TextView>(R.id.sign_cancel).setOnClickListener {
                    cancelBlock()
                }
            }
            container?.addView(loadingView)
            startLogin(option)
        }
    }

    private fun showAccountConfirmation(option: AccountOption) {
        val accountName = option.account.name
        val permitted = option.isAuthorized == true
        lifecycleScope.launch {
            updateButtons(visible = true, backToMulti = accountOptions.size > 1)
            container?.removeAllViews()
            val reloadView =
                LayoutInflater.from(requireContext()).inflate(R.layout.assisted_signin_back_consent_layout, null)
            reloadView.findViewById<TextView>(R.id.sign_account_email).text = accountName
            withContext(Dispatchers.IO) {
                PeopleManager.getDisplayName(requireContext(), accountName)
            }.let { reloadView.findViewById<TextView>(R.id.sign_account_display_name).text = it }
            withContext(Dispatchers.IO) {
                PeopleManager.getOwnerAvatarBitmap(requireContext(), accountName, false)
                    ?: PeopleManager.getOwnerAvatarBitmap(requireContext(), accountName, true)
            }.let { reloadView.findViewById<ImageView>(R.id.sign_account_photo).setImageBitmap(it) }
            withContext(Dispatchers.IO) {
                PeopleManager.getGivenName(requireContext(), accountName)
            }.let {
                reloadView.findViewById<MaterialButton>(R.id.sign_reloading_back).text =
                    if (it.isNullOrEmpty()) getString(R.string.credentials_assisted_continue) else String.format(
                        getString(R.string.credentials_assisted_continue_as_user_button_label), it
                    )
            }
            reloadView.findViewById<MaterialButton>(R.id.sign_reloading_back).setOnClickListener {
                reloadView.findViewById<ProgressBar>(R.id.sign_reloading_progress).visibility = View.VISIBLE
                showSignInProgress(option)
            }
            val clientAppLabel = requireContext().packageManager.getApplicationLabel(clientPackageName)
            reloadView.findViewById<TextView>(R.id.sign_reloading_title).text = if (!permitted) String.format(
                getString(R.string.credentials_assisted_signin_consent_header), clientAppLabel
            ) else String.format(getString(R.string.credentials_assisted_sign_back_title), clientAppLabel)
            val consentTextView = reloadView.findViewById<TextView>(R.id.sign_reloading_consent)
            consentTextView.text =
                String.format(getString(R.string.credentials_assisted_signin_consent), clientAppLabel)
            consentTextView.visibility = if (!permitted) View.VISIBLE else View.GONE
            container?.addView(reloadView)
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.setOnShowListener {
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            dialog.behavior.skipCollapsed = true
            dialog.setCanceledOnTouchOutside(false)
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (isSigningIn) {
                    cancelLogin(true)
                } else dialog.dismiss()
                return@setOnKeyListener true
            }
            return@setOnKeyListener false
        }
        return dialog
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        Log.d(TAG, "onCreateView")
        return inflater.inflate(R.layout.assisted_signin_google_dialog, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        Log.d(TAG, "onViewCreated")
        cancelBtn = view.findViewById(R.id.cancel)
        container = view.findViewById(R.id.google_sign_in_container)
        if (requireActivity().intent.getBooleanExtra(EXTRA_OFFER_PASSKEY, false)) {
            passkeyButton = view.findViewById<MaterialButton>(R.id.use_passkey).apply {
                isVisible = true
                setOnClickListener { usePasskey() }
            }
        }
    }

    private fun usePasskey() {
        accountsJob?.cancel()
        requireActivity().apply {
            setResult(RESULT_USE_PASSKEY)
            finish()
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        accountsJob?.cancel()
        val host = activity
        if (host != null && !host.isFinishing && !host.isChangingConfigurations) {
            cancelLogin()
            errorResult(Status.CANCELED)
        }
        super.onDismiss(dialog)
    }

    private fun updateButtons(visible: Boolean, backToMulti: Boolean = false) {
        passkeyButton?.isVisible = visible
        cancelBtn?.isVisible = visible
        cancelBtn?.setOnClickListener {
            if (backToMulti) showAccountPicker() else dismiss()
        }
    }

    private fun startLogin(option: AccountOption) {
        loginJob = lifecycleScope.launch {
            selectedAccount = option
            isSigningIn = true
            delay(3000)
            runCatching {
                val (_, googleSignInAccount) = withContext(Dispatchers.IO) {
                    performSignIn(
                        requireContext(), clientPackageName, options, option.account,
                        permitted = true, idNonce = beginSignInRequest.googleIdTokenRequestOptions.nonce
                    )
                }
                loginResult(googleSignInAccount)
            }.onFailure {
                if (it is CancellationException) throw it
                Log.d(TAG, "startLogin: error", it)
                errorResult()
            }
        }
    }

    fun cancelLogin(showChoose: Boolean = false) {
        Log.d(TAG, "cancelLogin")
        isSigningIn = false
        loginJob?.cancel()
        if (showChoose) selectedAccount?.let(::showAccountConfirmation)
    }

    private fun errorResult(status: Status = Status.INTERNAL_ERROR) {
        if (activity != null && activity is AssistedSignInActivity) {
            val assistedSignInActivity = activity as AssistedSignInActivity
            assistedSignInActivity.errorResult(status)
        }
        activity?.finish()
    }

    private fun loginResult(googleSignInAccount: GoogleSignInAccount?) {
        if (activity != null && activity is AssistedSignInActivity) {
            runCatching {
                val assistedSignInActivity = activity as AssistedSignInActivity
                AccountUtils.get(requireContext()).saveSelectedAccount(clientPackageName, googleSignInAccount?.account)
                assistedSignInActivity.loginResult(googleSignInAccount)
            }
        }
        activity?.finish()
    }

}
