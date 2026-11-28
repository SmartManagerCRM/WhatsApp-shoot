package com.smartmanager.whatsappshoot.platform

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.smartmanager.whatsappshoot.license.ActivationStore
import com.smartmanager.whatsappshoot.license.InstallKeyException
import com.smartmanager.whatsappshoot.license.InstallKeyProvider
import com.smartmanager.whatsappshoot.license.LicenseFormat
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The installation identity: an EC P-256 key pair generated inside the Android Keystore (StrongBox when the
 * device has it). The private key is non-exportable; it cannot be copied with the APK or the app's data.
 * The key is deleted by the system when the app is uninstalled or its data is cleared.
 */
class KeystoreInstallKeys(private val alias: String = ALIAS) : InstallKeyProvider {

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun publicKeyX509(): ByteArray? = try {
        keyStore().getCertificate(alias)?.publicKey?.encoded
    } catch (e: Exception) {
        null
    }

    override fun ensureKey(): ByteArray {
        // Never generate over an existing entry: if the Keystore is briefly unreadable, replacing the key would destroy the activation.
        val ks = try { keyStore() } catch (e: Exception) { throw InstallKeyException("Android Keystore unavailable", e) }
        val exists = try { ks.containsAlias(alias) } catch (e: Exception) { throw InstallKeyException("Android Keystore unavailable", e) }
        if (exists) {
            return try { ks.getCertificate(alias)?.publicKey?.encoded } catch (e: Exception) { null }
                ?: throw InstallKeyException("Installation key exists but could not be read")
        }
        try {
            try {
                generate(strongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            } catch (e: StrongBoxUnavailableException) {
                generate(strongBox = false)
            }
        } catch (e: Exception) {
            throw InstallKeyException("Android Keystore key generation failed", e)
        }
        return publicKeyX509() ?: throw InstallKeyException("Key not found after generation")
    }

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .apply { if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true) }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            .apply { initialize(spec) }
            .generateKeyPair()
    }

    override fun sign(data: ByteArray): ByteArray? = try {
        val key = keyStore().getKey(alias, null) as? PrivateKey
        if (key == null) null else Signature.getInstance(LicenseFormat.SIGNATURE_ALGORITHM).run {
            initSign(key)
            update(data)
            sign()
        }
    } catch (e: Exception) {
        null
    }

    override fun deleteKey() {
        try {
            keyStore().deleteEntry(alias)
        } catch (e: Exception) {
            // nothing sensible to do
        }
    }

    companion object {
        const val ALIAS = "wss_install_key_v1"
    }
}

/**
 * Two redundant slots in private SharedPreferences, each also kept as a private file: if the preferences file is ever lost or emptied (an interrupted write, a
 * cleaned cache, a restore) the license is read back from the files, so the customer never has to enter the code again. Writes are synchronous so a crash cannot half-write.
 */
class PrefsActivationStore(context: Context) : ActivationStore {
    private val prefs = context.getSharedPreferences("activation", Context.MODE_PRIVATE)
    private val dir = java.io.File(context.filesDir, "activation").apply { mkdirs() }
    private fun file(slot: Int) = java.io.File(dir, "slot$slot")

    override fun read(slot: Int): String? {
        prefs.getString("slot$slot", null)?.let { return it }
        val backup = try { file(slot).takeIf { it.exists() }?.readText(Charsets.UTF_8)?.takeIf { it.isNotEmpty() } } catch (e: Exception) { null } ?: return null
        com.smartmanager.whatsappshoot.logic.ActivityLog.add("license: record restored from its backup file (slot $slot)")
        prefs.edit().putString("slot$slot", backup).apply()
        return backup
    }

    override fun write(slot: Int, value: String) {
        if (!prefs.edit().putString("slot$slot", value).commit()) throw java.io.IOException("activation write failed")
        try {
            val tmp = java.io.File(dir, "slot$slot.tmp")
            tmp.writeText(value, Charsets.UTF_8)
            if (!tmp.renameTo(file(slot))) { file(slot).delete(); tmp.renameTo(file(slot)) }
        } catch (e: Exception) { /* the preferences copy is already stored; the file is only a backup */ }
    }

    override fun clear() {
        prefs.edit().clear().commit()
        try { dir.listFiles()?.forEach { it.delete() } } catch (e: Exception) { }
    }

    // Hub certificate: same two-place durability as the legacy record (preferences + private file).
    override fun readHubCert(): String? {
        prefs.getString("hubcert", null)?.let { return it }
        val backup = try { java.io.File(dir, "hubcert").takeIf { it.exists() }?.readText(Charsets.UTF_8)?.takeIf { it.isNotEmpty() } } catch (e: Exception) { null } ?: return null
        prefs.edit().putString("hubcert", backup).apply()
        return backup
    }

    override fun writeHubCert(value: String) {
        if (!prefs.edit().putString("hubcert", value).commit()) throw java.io.IOException("activation write failed")
        try { java.io.File(dir, "hubcert").writeText(value, Charsets.UTF_8) } catch (e: Exception) { /* preferences copy is stored; the file is only a backup */ }
    }

    override fun readControls(): String? = prefs.getString("controls", null)

    override fun writeControls(value: String) {
        if (!prefs.edit().putString("controls", value).commit()) throw java.io.IOException("control write failed")
    }

    override fun readTimeMark(): Long = prefs.getLong("timeMark", 0L)

    override fun writeTimeMark(value: Long) {
        prefs.edit().putLong("timeMark", value).apply()
    }
}
