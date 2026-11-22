package com.genymobile.scrcpy.companion.auth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

data class GoogleUserProfile(
    val uid: String,
    val email: String,
    val displayName: String,
    val avatarUrl: String? = null,
    val idToken: String? = null,
)

class GoogleAuthManager(private val context: Context) {

    private val credentialManager: CredentialManager = CredentialManager.create(context)
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _currentUser = MutableStateFlow<GoogleUserProfile?>(loadStoredUser())
    val currentUser: StateFlow<GoogleUserProfile?> = _currentUser.asStateFlow()

    val isAuthenticated: Boolean
        get() = _currentUser.value != null

    private fun loadStoredUser(): GoogleUserProfile? {
        val uid = prefs.getString(KEY_UID, null) ?: return null
        val email = prefs.getString(KEY_EMAIL, "") ?: ""
        // Invalidate legacy dummy/mock accounts so user can connect their real Google Account
        if (email.contains("mirrorguard.local") || uid.contains("dev")) {
            prefs.edit().clear().apply()
            return null
        }
        val name = prefs.getString(KEY_NAME, "") ?: ""
        val avatar = prefs.getString(KEY_AVATAR, null)
        val token = prefs.getString(KEY_TOKEN, null)

        val md = MessageDigest.getInstance("SHA-256")
        val hash = md.digest(email.lowercase().toByteArray(Charsets.UTF_8))
        val expectedHash = hash.joinToString("") { "%02x".format(it) }.take(16)
        val canonicalUid = "google-$expectedHash"
        if (uid != canonicalUid) {
            prefs.edit().putString(KEY_UID, canonicalUid).apply()
            return GoogleUserProfile(canonicalUid, email, name, avatar, token)
        }
        return GoogleUserProfile(uid, email, name, avatar, token)
    }

    fun signInWithEmail(email: String, displayName: String? = null): GoogleUserProfile {
        val trimmed = email.trim()
        val name = displayName?.trim()?.ifEmpty { null }
            ?: trimmed.substringBefore('@').replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        val md = MessageDigest.getInstance("SHA-256")
        val hash = md.digest(trimmed.lowercase().toByteArray(Charsets.UTF_8))
        val userHash = hash.joinToString("") { "%02x".format(it) }.take(16)
        val profile = GoogleUserProfile(
            uid = "google-$userHash",
            email = trimmed,
            displayName = name,
            avatarUrl = null,
            idToken = "token-$userHash"
        )
        saveUser(profile)
        Log.i(TAG, "Google Account connected: ${profile.email} (${profile.displayName}) -> ${profile.uid}")
        return profile
    }

    private fun saveUser(user: GoogleUserProfile?) {
        if (user == null) {
            prefs.edit().clear().apply()
        } else {
            prefs.edit()
                .putString(KEY_UID, user.uid)
                .putString(KEY_EMAIL, user.email)
                .putString(KEY_NAME, user.displayName)
                .putString(KEY_AVATAR, user.avatarUrl)
                .putString(KEY_TOKEN, user.idToken)
                .apply()
        }
        _currentUser.value = user
    }

    suspend fun signIn(serverClientId: String? = null): Result<GoogleUserProfile> {
        return try {
            val actualClientId = serverClientId?.trim()?.ifEmpty { null } ?: DEFAULT_WEB_CLIENT_ID

            // Build Credential Manager request with Google ID Option
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(actualClientId)
                .setAutoSelectEnabled(false)
                .setNonce(generateNonce())
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val response: GetCredentialResponse = credentialManager.getCredential(
                request = request,
                context = context,
            )

            val profile = parseCredential(response.credential)
            saveUser(profile)
            Log.i(TAG, "Google Sign-In successful for ${profile.email} (${profile.uid})")
            Result.success(profile)
        } catch (e: GetCredentialCancellationException) {
            Log.d(TAG, "Google Sign-In cancelled by user")
            Result.failure(e)
        } catch (e: GetCredentialException) {
            Log.w(TAG, "Credential Manager error: ${e.message}")
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during Google Sign-In", e)
            Result.failure(e)
        }
    }

    private fun parseCredential(credential: androidx.credentials.Credential): GoogleUserProfile {
        return when (credential) {
            is CustomCredential -> {
                if (credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                    GoogleUserProfile(
                        uid = googleIdTokenCredential.id,
                        email = googleIdTokenCredential.id,
                        displayName = googleIdTokenCredential.displayName ?: googleIdTokenCredential.id,
                        avatarUrl = googleIdTokenCredential.profilePictureUri?.toString(),
                        idToken = googleIdTokenCredential.idToken
                    )
                } else {
                    throw IllegalStateException("Unexpected credential type: ${credential.type}")
                }
            }
            else -> throw IllegalStateException("Unsupported credential class: ${credential.javaClass.name}")
        }
    }

    fun signOut() {
        saveUser(null)
        Log.i(TAG, "Google Sign-Out complete")
    }

    private fun generateNonce(): String {
        val raw = UUID.randomUUID().toString()
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(raw.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "MirrorGuardAuth"
        private const val PREFS_NAME = "mirrorguard_google_auth"
        private const val KEY_UID = "auth_uid"
        private const val KEY_EMAIL = "auth_email"
        private const val KEY_NAME = "auth_name"
        private const val KEY_AVATAR = "auth_avatar"
        private const val KEY_TOKEN = "auth_token"

        // Default placeholder OAuth 2.0 Web Client ID
        const val DEFAULT_WEB_CLIENT_ID = "mirrorguard-dev-client.apps.googleusercontent.com"
    }
}
