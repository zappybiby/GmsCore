/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.credentials.identity

import android.content.Intent
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.credentials.Credential
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialResponse
import androidx.credentials.PasswordCredential
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialNoCreateOptionException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.provider.PendingIntentHandler
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.identity.BeginSignInRequest
import com.google.android.gms.auth.api.identity.SignInCredential
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.fido.Fido.FIDO2_KEY_CREDENTIAL_EXTRA
import com.google.android.gms.fido.fido2.api.common.AuthenticatorErrorResponse
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialRequestOptions
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CredentialOption
import com.google.android.gms.identitycredentials.GetCredentialRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.credentials.buildAssistedSignInIntent
import org.microg.gms.auth.credentials.buildFidoAuthenticateIntent
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_ANDROIDX_AUTO_SELECT
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_BUNDLE_KEY_DISPLAY_NAME
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_BUNDLE_KEY_FAMILY_NAME
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_BUNDLE_KEY_GIVEN_NAME
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_BUNDLE_KEY_ID
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_BUNDLE_KEY_ID_TOKEN
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_BUNDLE_KEY_PROFILE_PICTURE_URI
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_FILTER_BY_AUTHORIZED_ACCOUNTS
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_NONCE
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_SERVER_CLIENT_ID
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_SIWG_NONCE
import org.microg.gms.auth.credentials.provider.GOOGLE_ID_SIWG_SERVER_CLIENT_ID
import org.microg.gms.auth.credentials.provider.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import org.microg.gms.auth.credentials.provider.getMatchingPasskeys
import org.microg.gms.auth.credentials.provider.parsePublicKeyCredentialCreationOptions
import org.microg.gms.auth.credentials.provider.parsePublicKeyCredentialRequestOptions
import org.microg.gms.auth.credentials.provider.toJson
import org.microg.gms.auth.signin.AssistedSignInFragment
import org.microg.gms.auth.signin.BEGIN_SIGN_IN_REQUEST
import org.microg.gms.fido.core.Database
import org.microg.gms.fido.core.transport.Transport
import org.microg.gms.fido.core.transport.screenlock.ScreenLockTransportHandler
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_PRESELECTED_TRANSPORT
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_USER_CANCELED
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.SOURCE_APP
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.TYPE_REGISTER
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.TYPE_SIGN
import org.microg.gms.identitycredentials.EXTRA_CALLING_PACKAGE
import org.microg.gms.identitycredentials.EXTRA_CREATE_REQUEST
import org.microg.gms.identitycredentials.EXTRA_GET_REQUEST
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredential as FidoPublicKeyCredential

private const val TAG = "IdentityCredChooser"
private const val STANDARD_GOOGLE_ID_TOKEN_TYPE =
    "com.google.android.libraries.identity.googleid.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL"

class IdentityCredentialChooserActivity : AppCompatActivity() {

    private lateinit var clientPackageName: String
    private var isCreatePath = false
    private var requestedGoogleIdType: String? = null
    private var passkeyIntent: Intent? = null

    private val googleSignInLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handleSignInResult(result.resultCode, result.data)
    }
    private val passkeyLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handleFidoResult(result.resultCode, result.data)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        clientPackageName = intent.getStringExtra(EXTRA_CALLING_PACKAGE).orEmpty()
        if (savedInstanceState != null) {
            isCreatePath = savedInstanceState.getBoolean(STATE_IS_CREATE)
            requestedGoogleIdType = savedInstanceState.getString(STATE_GOOGLE_ID_TYPE)
            passkeyIntent = BundleCompat.getParcelable(savedInstanceState, STATE_PASSKEY_INTENT, Intent::class.java)
            // If the user rotates the phone, Android still sends us the result from the first prompt.
            // Don't open a second one.
            if (isCreatePath || requestedGoogleIdType != null || passkeyIntent != null) return
        }
        lifecycleScope.launch { handleRequest() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_IS_CREATE, isCreatePath)
        outState.putString(STATE_GOOGLE_ID_TYPE, requestedGoogleIdType)
        outState.putParcelable(STATE_PASSKEY_INTENT, passkeyIntent)
    }

    private suspend fun handleRequest() {
        runCatching {
            val getRequest = readNestedParcelable(EXTRA_GET_REQUEST, GetCredentialRequest::class.java)
            val createRequest = readNestedParcelable(EXTRA_CREATE_REQUEST, CreateCredentialRequest::class.java)
            when {
                getRequest != null -> {
                    Log.d(TAG, "onCreate get pkg=$clientPackageName options=${getRequest.credentialOptions.size}")
                    routeGet(getRequest)
                }
                createRequest != null -> {
                    isCreatePath = true
                    Log.d(TAG, "onCreate create pkg=$clientPackageName type=${createRequest.type}")
                    routeCreate(createRequest)
                }
                else -> finishWithGetException(GetCredentialUnknownException("Missing request payload"))
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Log.e(TAG, "Credential request failed", e)
            if (isCreatePath) finishWithCreateException(CreateCredentialUnknownException(e.message ?: "Internal error"))
            else finishWithGetException(GetCredentialUnknownException(e.message ?: "Internal error"))
        }
    }

    private suspend fun routeGet(request: GetCredentialRequest) {
        val options = request.credentialOptions
        val preferImmediate = request.data.getBoolean(PREFER_IMMEDIATELY_AVAILABLE_CREDENTIALS)
        // An app can list a password before Google sign-in, so check the whole list.
        // Google and Morphe use different names for the same sign-in option.
        val googleOptions = options.filter {
            it.type == STANDARD_GOOGLE_ID_TOKEN_TYPE || it.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        }
        val googleId = googleOptions.firstOrNull { !it.googleClientId.isNullOrBlank() }
        var passkeyError: GetCredentialException? = null
        for (option in options) {
            if (option.type != PublicKeyCredential.TYPE_PUBLIC_KEY_CREDENTIAL) continue
            try {
                passkeyIntent = buildPasskeySignInIntent(option, preferImmediate)
                break
            } catch (e: GetCredentialException) {
                // Save this error in case we can't offer another passkey or Google sign-in.
                passkeyError = e
            }
        }
        if (googleId != null) return startGoogleSignIn(googleId, preferImmediate)
        passkeyIntent?.let { return passkeyLauncher.launch(it) }
        passkeyError?.let { return finishWithGetException(it) }
        if (googleOptions.isNotEmpty()) {
            return finishWithGetException(NoCredentialException("GoogleIdToken option missing serverClientId"))
        }

        val message = when (val type = options.firstOrNull()?.type) {
            null -> "No credential options requested"
            PasswordCredential.TYPE_PASSWORD_CREDENTIAL -> "Password credentials are not stored"
            else -> "Unsupported type: $type"
        }
        finishWithGetException(NoCredentialException(message))
    }

    private suspend fun buildPasskeySignInIntent(option: CredentialOption, preferImmediate: Boolean): Intent {
        if (SDK_INT < 24) throw GetCredentialUnsupportedException("Passkeys require Android 7 or later")
        val json = option.credentialRetrievalData?.getString(PUBKEY_REQ_JSON_KEY)
            ?: throw NoCredentialException("Passkey request missing requestJson")
        val options = try {
            JSONObject(json).parsePublicKeyCredentialRequestOptions()
        } catch (e: Exception) {
            Log.e(TAG, "Passkey JSON parse failed", e)
            throw GetCredentialUnknownException("Invalid passkey requestJson")
        }
        // Only require a passkey on this device if the app asks for one it can use right away.
        // Otherwise, the user can use a passkey from another device.
        if (preferImmediate && !hasImmediatelyAvailablePasskey(options)) {
            throw NoCredentialException("No matching local passkey")
        }
        return buildFidoAuthenticateIntent(SOURCE_APP, options.serializeToBytes(), clientPackageName, TYPE_SIGN).apply {
            if (preferImmediate) putExtra(KEY_PRESELECTED_TRANSPORT, Transport.SCREEN_LOCK.name)
        }
    }

    @RequiresApi(24)
    private suspend fun hasImmediatelyAvailablePasskey(options: PublicKeyCredentialRequestOptions): Boolean =
        withContext(Dispatchers.IO) {
            val activity = this@IdentityCredentialChooserActivity
            val screenLock = ScreenLockTransportHandler(activity)
            if (!screenLock.isSupported) return@withContext false
            val matches = Database(activity).getMatchingPasskeys(options)
            if (options.allowList.isNullOrEmpty()) {
                matches.any { screenLock.shouldBeUsedInstantly(options, it.credential) }
            } else {
                matches.isNotEmpty() && screenLock.shouldBeUsedInstantly(options)
            }
        }

    private fun routeCreate(req: CreateCredentialRequest) {
        when (req.type) {
            PublicKeyCredential.TYPE_PUBLIC_KEY_CREDENTIAL -> startPasskeyCreate(req)
            else -> finishWithCreateException(CreateCredentialNoCreateOptionException("Unsupported create type: ${req.type}"))
        }
    }

    private fun startPasskeyCreate(req: CreateCredentialRequest) {
        val requestJson = req.requestJson ?: req.credentialData.getString(PUBKEY_REQ_JSON_KEY)
        if (requestJson.isNullOrBlank()) {
            return finishWithCreateException(CreateCredentialUnknownException("Passkey create missing requestJson"))
        }
        val pkOptions = runCatching {
            JSONObject(requestJson).parsePublicKeyCredentialCreationOptions()
        }.getOrElse {
            Log.e(TAG, "Passkey create JSON parse failed", it)
            return finishWithCreateException(CreateCredentialUnknownException("Invalid passkey requestJson"))
        }
        val fidoIntent = buildFidoAuthenticateIntent(SOURCE_APP, pkOptions.serializeToBytes(), clientPackageName, TYPE_REGISTER)
        passkeyLauncher.launch(fidoIntent)
    }

    private val CredentialOption.googleClientId: String?
        get() = credentialRetrievalData?.let {
            it.getString(GOOGLE_ID_SERVER_CLIENT_ID) ?: it.getString(GOOGLE_ID_SIWG_SERVER_CLIENT_ID)
        }

    private fun startGoogleSignIn(option: CredentialOption, preferImmediate: Boolean) {
        requestedGoogleIdType = option.type
        val data = requireNotNull(option.credentialRetrievalData)
        val serverClientId = requireNotNull(option.googleClientId)
        val nonce = data.getString(GOOGLE_ID_NONCE) ?: data.getString(GOOGLE_ID_SIWG_NONCE)
        val filterByAuthorized = data.getBoolean(GOOGLE_ID_FILTER_BY_AUTHORIZED_ACCOUNTS, false)
        val autoSelect = data.getBoolean(GOOGLE_ID_ANDROIDX_AUTO_SELECT, false)

        val signInRequest = BeginSignInRequest.Builder()
            .setGoogleIdTokenRequestOptions(
                BeginSignInRequest.GoogleIdTokenRequestOptions.builder()
                    .setSupported(true)
                    .setServerClientId(serverClientId)
                    .setFilterByAuthorizedAccounts(filterByAuthorized)
                    .apply { nonce?.let { setNonce(it) } }
                    .build()
            )
            .setAutoSelectEnabled(autoSelect && passkeyIntent == null)
            .setPreferImmediatelyAvailableCredentials(preferImmediate)
            .build()

        val googleSignInOptions = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestIdToken(serverClientId)
            .build()

        val signInIntent = buildAssistedSignInIntent(
            requestExtraKey = BEGIN_SIGN_IN_REQUEST,
            serializedRequest = SafeParcelableSerializer.serializeToBytes(signInRequest),
            googleSignInOptions = googleSignInOptions,
            callingPackage = clientPackageName
        ).apply {
            putExtra(AssistedSignInFragment.EXTRA_FROM_CREDENTIAL_MANAGER, true)
            putExtra(AssistedSignInFragment.EXTRA_OFFER_PASSKEY, passkeyIntent != null)
        }
        googleSignInLauncher.launch(signInIntent)
    }

    private fun handleFidoResult(resultCode: Int, data: Intent?) {
        if (isCreatePath && (resultCode != RESULT_OK || data == null)) {
            return finishWithCreateException(CreateCredentialUnknownException("Passkey flow canceled"))
        }
        if (!isCreatePath && (resultCode == RESULT_CANCELED || data?.getBooleanExtra(KEY_USER_CANCELED, false) == true)) {
            return finishWithGetException(GetCredentialCancellationException("Passkey flow canceled"))
        }
        runCatching {
            val credentialBytes = data?.getByteArrayExtra(FIDO2_KEY_CREDENTIAL_EXTRA)
                ?: throw IllegalStateException("FIDO returned no credential")
            val publicKeyCredential = FidoPublicKeyCredential.deserializeFromBytes(credentialBytes)
            (publicKeyCredential.response as? AuthenticatorErrorResponse)?.let { err ->
                throw IllegalStateException(err.errorMessage ?: err.errorCode.toString())
            }
            val json = publicKeyCredential.toJson()
            if (isCreatePath) {
                finishWithCreateResponse(json)
            } else {
                finishWithCredential(PublicKeyCredential(json))
            }
        }.onFailure { e ->
            Log.e(TAG, "handleFidoResult failed", e)
            val msg = e.message ?: "FIDO result error"
            if (isCreatePath) finishWithCreateException(CreateCredentialUnknownException(msg))
            else finishWithGetException(GetCredentialUnknownException(msg))
        }
    }

    private fun handleSignInResult(resultCode: Int, data: Intent?) {
        runCatching {
            if (resultCode == AssistedSignInFragment.RESULT_USE_PASSKEY) {
                return passkeyLauncher.launch(checkNotNull(passkeyIntent))
            }
            if (resultCode != RESULT_OK) {
                val status = data?.getByteArrayExtra(AuthConstants.STATUS)?.let {
                    SafeParcelableSerializer.deserializeFromBytes(it, Status.CREATOR)
                }
                val exception = when (status?.statusCode) {
                    CommonStatusCodes.SIGN_IN_REQUIRED -> NoCredentialException(status.statusMessage)
                    CommonStatusCodes.CANCELED, null -> GetCredentialCancellationException("Sign-in canceled")
                    else -> GetCredentialUnknownException(status.statusMessage ?: "Google sign-in failed")
                }
                return finishWithGetException(exception)
            }
            val bytes = data?.getByteArrayExtra(AuthConstants.SIGN_IN_CREDENTIAL)
                ?: throw IllegalStateException("Sign-in result missing credential")
            val credential = SafeParcelableSerializer.deserializeFromBytes(bytes, SignInCredential.CREATOR)
            val idToken = credential.googleIdToken
            check(!idToken.isNullOrBlank()) { "Sign-in result missing Google ID token" }
            val credentialData = Bundle().apply {
                putString(GOOGLE_ID_BUNDLE_KEY_ID, credential.id)
                putString(GOOGLE_ID_BUNDLE_KEY_ID_TOKEN, idToken)
                credential.displayName?.let { putString(GOOGLE_ID_BUNDLE_KEY_DISPLAY_NAME, it) }
                credential.givenName?.let { putString(GOOGLE_ID_BUNDLE_KEY_GIVEN_NAME, it) }
                credential.familyName?.let { putString(GOOGLE_ID_BUNDLE_KEY_FAMILY_NAME, it) }
                credential.profilePictureUri?.let { putParcelable(GOOGLE_ID_BUNDLE_KEY_PROFILE_PICTURE_URI, it) }
            }
            finishWithCredential(CustomCredential(checkNotNull(requestedGoogleIdType), credentialData))
        }.onFailure { e ->
            Log.e(TAG, "handleSignInResult failed", e)
            finishWithGetException(GetCredentialUnknownException(e.message ?: "Sign-in result error"))
        }
    }

    // On Android 13 and earlier, the app expects the sign-in result in a Bundle.
    // On Android 14 and later, sending the same Bundle makes the app think we never replied.
    private fun finishWithCredential(credential: Credential) {
        val result = Intent()
        if (SDK_INT >= 34) {
            PendingIntentHandler.setGetCredentialResponse(result, GetCredentialResponse(credential))
        } else {
            val data = bundleOf(
                PROVIDER_EXTRA_CREDENTIAL_TYPE to credential.type,
                PROVIDER_EXTRA_CREDENTIAL_DATA to credential.data
            )
            result.putExtra(EXTRA_GET_RESPONSE_BUNDLE, data)
        }
        finishWithResult(result)
    }

    private fun finishWithCreateResponse(json: String) {
        val data = bundleOf(
            PROVIDER_EXTRA_CREATE_RESPONSE_TYPE to PublicKeyCredential.TYPE_PUBLIC_KEY_CREDENTIAL,
            PROVIDER_EXTRA_CREATE_REQUEST_DATA to bundleOf(PUBKEY_RES_REG_JSON_KEY to json)
        )
        finishWithResult(Intent().putExtra(EXTRA_CREATE_RESPONSE_BUNDLE, data))
    }

    private fun finishWithGetException(e: GetCredentialException) {
        if (SDK_INT >= 34) {
            finishWithResult(Intent().also { PendingIntentHandler.setGetCredentialException(it, e) })
        } else {
            finishWithExceptionBundle(EXTRA_GET_EXCEPTION_BUNDLE, e.type, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun finishWithCreateException(e: CreateCredentialException) {
        finishWithExceptionBundle(EXTRA_CREATE_EXCEPTION_BUNDLE, e.type, e.message ?: e.javaClass.simpleName)
    }

    private fun finishWithExceptionBundle(extraKey: String, type: String, message: String) {
        val bundle = bundleOf(
            PROVIDER_EXTRA_EXCEPTION_TYPE to type,
            PROVIDER_EXTRA_EXCEPTION_MESSAGE to message
        )
        finishWithResult(Intent().putExtra(extraKey, bundle))
    }

    private fun finishWithResult(result: Intent) {
        setResult(RESULT_OK, result)
        finish()
    }

    private fun <T : Parcelable> readNestedParcelable(name: String, clazz: Class<T>): T? =
        intent.getBundleExtra(name)?.let { bundle ->
            bundle.classLoader = clazz.classLoader
            BundleCompat.getParcelable(bundle, name, clazz)
        }

    companion object {
        private const val STATE_IS_CREATE = "isCreate"
        private const val STATE_GOOGLE_ID_TYPE = "googleIdType"
        private const val STATE_PASSKEY_INTENT = "passkeyIntent"
        private const val PREFER_IMMEDIATELY_AVAILABLE_CREDENTIALS =
            "androidx.credentials.BUNDLE_KEY_PREFER_IMMEDIATELY_AVAILABLE_CREDENTIALS"

        private const val EXTRA_GET_RESPONSE_BUNDLE = "android.service.credentials.extra.GET_CREDENTIAL_RESPONSE"
        private const val EXTRA_GET_EXCEPTION_BUNDLE = "android.service.credentials.extra.GET_CREDENTIAL_EXCEPTION"
        private const val EXTRA_CREATE_RESPONSE_BUNDLE = "android.service.credentials.extra.CREATE_CREDENTIAL_RESPONSE"
        private const val EXTRA_CREATE_EXCEPTION_BUNDLE = "android.service.credentials.extra.CREATE_CREDENTIAL_EXCEPTION"
        private const val PROVIDER_EXTRA_CREDENTIAL_TYPE = "androidx.credentials.provider.extra.EXTRA_CREDENTIAL_TYPE"
        private const val PROVIDER_EXTRA_CREDENTIAL_DATA = "androidx.credentials.provider.extra.EXTRA_CREDENTIAL_DATA"
        private const val PROVIDER_EXTRA_CREATE_RESPONSE_TYPE = "androidx.credentials.provider.extra.CREATE_CREDENTIAL_RESPONSE_TYPE"
        private const val PROVIDER_EXTRA_CREATE_REQUEST_DATA = "androidx.credentials.provider.extra.CREATE_CREDENTIAL_REQUEST_DATA"
        private const val PROVIDER_EXTRA_EXCEPTION_TYPE = "androidx.credentials.provider.extra.CREATE_CREDENTIAL_EXCEPTION_TYPE"
        private const val PROVIDER_EXTRA_EXCEPTION_MESSAGE = "androidx.credentials.provider.extra.CREATE_CREDENTIAL_EXCEPTION_MESSAGE"

        private const val PUBKEY_REQ_JSON_KEY = "androidx.credentials.BUNDLE_KEY_REQUEST_JSON"
        private const val PUBKEY_RES_REG_JSON_KEY = "androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON"
    }
}
