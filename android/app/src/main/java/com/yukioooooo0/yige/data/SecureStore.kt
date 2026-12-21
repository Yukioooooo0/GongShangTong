package com.yukioooooo0.yige.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** 凭据加密存储（Keystore 背书）。密码/token 不打日志。 */
object SecureStore {
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        prefs = EncryptedSharedPreferences.create(
            context,
            "yige-secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private fun p(): SharedPreferences =
        checkNotNull(prefs) { "SecureStore 未初始化" }

    fun saveAccount(account: Account) {
        p().edit().putString("account", account.toJson()).apply()
    }

    fun loadAccount(): Account? =
        p().getString("account", null)?.let { Account.fromJson(it) }

    fun clearAccount() {
        p().edit().remove("account").apply()
    }

    fun saveLeaveCredential(credential: LeaveCredential) {
        p().edit().putString("leave-credential", credential.toJson()).apply()
    }

    fun loadLeaveCredential(): LeaveCredential? =
        p().getString("leave-credential", null)?.let { LeaveCredential.fromJson(it) }

    fun clearLeaveCredential() {
        p().edit().remove("leave-credential").apply()
    }
}
