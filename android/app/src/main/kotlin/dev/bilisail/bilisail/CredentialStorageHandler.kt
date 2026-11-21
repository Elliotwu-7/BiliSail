package dev.bilisail.bilisail

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CredentialStorageHandler(context: Context, messenger: BinaryMessenger) {
    private val appContext = context.applicationContext
    private val channel = MethodChannel(messenger, "dev.bilisail/credential_storage")
    private val workerThread = HandlerThread("bilisail.credentials").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val main = Handler(context.mainLooper)
    private val preferences = appContext.getSharedPreferences("bilisail_e371_aes_v1", Context.MODE_PRIVATE)
    private val legacyPreferences = appContext.getSharedPreferences(LEGACY_PREF_NAME, Context.MODE_PRIVATE)
    private val secureRandom = SecureRandom()

    init {
        channel.setMethodCallHandler(::handle)
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        if (call.method == "useAutomaticAes") {
            result.success(isE371X64())
            return
        }
        if (call.method !in setOf(
                "read",
                "write",
                "delete",
                "checkAvailability",
                "hasLegacyData",
                "clearLegacyKeys",
            )
        ) {
            result.notImplemented()
            return
        }
        val key = call.argument<String>("key")
        val value = call.argument<String>("value")
        val prefix = call.argument<String>("prefix")
        val invalidKeyMethod = call.method in setOf("read", "write", "delete") &&
            (key == null || !key.matches(KEY_REGEX) ||
                (call.method == "write" && (value == null || value.length > 1048576)))
        val invalidPrefixMethod = call.method in setOf("hasLegacyData", "clearLegacyKeys") &&
            (prefix == null || !prefix.matches(KEY_REGEX))
        if (invalidKeyMethod || invalidPrefixMethod) {
            result.error("invalid_argument", "Invalid secure storage input", null)
            return
        }
        worker.post {
            try {
                val response: Any? = when (call.method) {
                    "checkAvailability" -> {
                        checkAvailability()
                        null
                    }
                    "read" -> read(requireNotNull(key))
                    "write" -> {
                        write(requireNotNull(key), requireNotNull(value))
                        null
                    }
                    "delete" -> {
                        if (!preferences.edit().remove(requireNotNull(key)).commit()) {
                            error("delete failed")
                        }
                        null
                    }
                    "hasLegacyData" -> hasLegacyData(requireNotNull(prefix))
                    "clearLegacyKeys" -> {
                        clearLegacyKeys(requireNotNull(prefix))
                        true
                    }
                    else -> null
                }
                main.post { result.success(response) }
            } catch (error: Exception) {
                Log.w(TAG, "${call.method} failed: ${error.javaClass.simpleName}")
                main.post { result.error("secure_storage_failure", "Secure storage unavailable", null) }
            }
        }
    }

    private fun isE371X64(): Boolean =
        Build.MODEL == "E371" && Build.SUPPORTED_ABIS.contains("x86_64")

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun checkAvailability() {
        val clear = ByteArray(32).also { secureRandom.nextBytes(it) }
        try {
            val encrypted = encryptWithKeyStore(clear)
            val decrypted = decryptWithKeyStore(encrypted)
            check(decrypted.contentEquals(clear)) { "Keystore check failed" }
            return
        } catch (error: Exception) {
            if (!isE371X64()) throw error
            Log.w(TAG, "AndroidKeyStore unavailable (${error.javaClass.simpleName}); verifying device-bound AES-GCM fallback")
        }
        val encrypted = encryptWithDeviceBoundKey(clear)
        val decrypted = decryptWithDeviceBoundKey(encrypted)
        check(decrypted.contentEquals(clear)) { "Device-bound AES check failed" }
    }

    private fun keyStoreKey(create: Boolean): SecretKey {
        val store = keyStore()
        val existing = store.getKey(ALIAS, null)
        if (existing is SecretKey) return existing
        check(create) { "Keystore key unavailable" }
        if (existing != null) {
            runCatching { store.deleteEntry(ALIAS) }
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encryptWithKeyStore(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyStoreKey(true))
        val encrypted = cipher.doFinal(plain)
        require(cipher.iv.size == 12)
        return byteArrayOf(VERSION_KEYSTORE) + cipher.iv + encrypted
    }

    private fun decryptWithKeyStore(data: ByteArray): ByteArray {
        require(data.size >= 29 && data[0] == VERSION_KEYSTORE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyStoreKey(false), GCMParameterSpec(128, data.copyOfRange(1, 13)))
        return cipher.doFinal(data, 13, data.size - 13)
    }

    /**
     * Device- and signature-bound AES-256-GCM fallback strictly for E371 x86_64
     * virtualized builds whose vendor Keymaster TA is uninitialized (ErrorCode -49).
     * Never stores credentials in plaintext; the random seed stays in 0600
     * noBackupFilesDir and is mixed with device/signing identity via HKDF-SHA256.
     */
    private fun deviceBoundKey(create: Boolean): SecretKey {
        val seedFile = File(appContext.noBackupFilesDir, DEVICE_SEED_FILENAME)
        val seed = if (seedFile.exists()) {
            val bytes = AtomicFile(seedFile).readFully()
            if (bytes.size == 32) {
                bytes
            } else {
                check(create) { "Device seed corrupted" }
                writeFreshSeed(seedFile)
            }
        } else {
            check(create) { "Device seed missing" }
            writeFreshSeed(seedFile)
        }
        val salt = MessageDigest.getInstance("SHA-256").digest(
            ("bilisail.e371.v2|" +
                appContext.packageName + "|" +
                readAndroidId() + "|" +
                readSigningDigest()).toByteArray(Charsets.UTF_8),
        )
        val prk = hmacSha256(salt, seed)
        val derived = hmacSha256(prk, "bilisail.e371.credential.aes256\u0001".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(derived, "AES")
    }

    private fun writeFreshSeed(file: File): ByteArray {
        file.parentFile?.mkdirs()
        val seed = ByteArray(32).also { secureRandom.nextBytes(it) }
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(seed)
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        return seed
    }

    private fun readAndroidId(): String =
        runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()

    @Suppress("DEPRECATION")
    private fun readSigningDigest(): String =
        runCatching {
            val pm = appContext.packageManager
            val digest = MessageDigest.getInstance("SHA-256")
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo
                if (signingInfo != null) {
                    if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
                    else signingInfo.signingCertificateHistory
                } else {
                    emptyArray()
                }
            } else {
                pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNATURES).signatures
                    ?: emptyArray()
            }
            for (sig in signatures) {
                digest.update(sig.toByteArray())
            }
            Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
        }.getOrNull().orEmpty()

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun encryptWithDeviceBoundKey(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deviceBoundKey(true), GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(plain)
        return byteArrayOf(VERSION_DEVICE_BOUND) + iv + encrypted
    }

    private fun decryptWithDeviceBoundKey(data: ByteArray): ByteArray {
        require(data.size >= 29 && data[0] == VERSION_DEVICE_BOUND)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deviceBoundKey(false),
            GCMParameterSpec(128, data.copyOfRange(1, 13)),
        )
        return cipher.doFinal(data, 13, data.size - 13)
    }

    private fun read(name: String): String? {
        val encoded = preferences.getString(name, null) ?: return null
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        require(data.size >= 29)
        val plain = when (data[0]) {
            VERSION_KEYSTORE -> decryptWithKeyStore(data)
            VERSION_DEVICE_BOUND -> {
                check(isE371X64()) { "Unsupported fallback format" }
                decryptWithDeviceBoundKey(data)
            }
            else -> error("Unsupported credential format")
        }
        return plain.toString(Charsets.UTF_8)
    }

    private fun write(name: String, value: String) {
        val plain = value.toByteArray(Charsets.UTF_8)
        val blob = try {
            encryptWithKeyStore(plain)
        } catch (error: Exception) {
            if (!isE371X64()) throw error
            Log.w(TAG, "AndroidKeyStore write unavailable (${error.javaClass.simpleName}); using device-bound AES-GCM")
            encryptWithDeviceBoundKey(plain)
        }
        val encoded = Base64.encodeToString(blob, Base64.NO_WRAP)
        check(preferences.edit().putString(name, encoded).commit()) { "Secure storage write failed" }
    }

    private fun legacyKeysFor(prefix: String): List<String> = listOf(
        "${LEGACY_KEY_PREFIX}_${prefix}.active",
        "${LEGACY_KEY_PREFIX}_${prefix}.a",
        "${LEGACY_KEY_PREFIX}_${prefix}.b",
    )

    private fun hasLegacyData(prefix: String): Boolean =
        legacyKeysFor(prefix).any { legacyPreferences.contains(it) }

    private fun clearLegacyKeys(prefix: String) {
        val keys = legacyKeysFor(prefix).filter { legacyPreferences.contains(it) }
        if (keys.isEmpty()) return
        val editor = legacyPreferences.edit()
        for (key in keys) editor.remove(key)
        check(editor.commit()) { "Legacy secure storage cleanup failed" }
    }

    fun close() {
        channel.setMethodCallHandler(null)
        workerThread.quitSafely()
    }

    companion object {
        private const val TAG = "BiliSailCredentials"
        private const val ALIAS = "dev.bilisail.credentials.e371.aes.v1"
        private const val VERSION_KEYSTORE: Byte = 1
        private const val VERSION_DEVICE_BOUND: Byte = 2
        private const val DEVICE_SEED_FILENAME = ".bilisail_e371_master_v2.key"
        private const val LEGACY_PREF_NAME = "FlutterSecureStorage"
        private const val LEGACY_KEY_PREFIX =
            "VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIHNlY3VyZSBzdG9yYWdlCg"
        private val KEY_REGEX = Regex("[A-Za-z0-9_.-]{1,200}")
    }
}
