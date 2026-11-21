package dev.bilisail.validation.keystore;

import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

public final class KeystoreProbe extends Instrumentation {
    private Bundle arguments;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments;
        start();
    }

    @Override
    public void onStart() {
        if (arguments.containsKey("phase")) {
            crossProcessProbe();
            return;
        }
        Bundle result = new Bundle();
        String prefix = "bilisail.validation." + UUID.randomUUID();
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
                generator.initialize(new KeyGenParameterSpec.Builder(
                    prefix + ".rsa", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setKeySize(2048)
                    .build());
                generator.generateKeyPair();
                result.putString("rsa", "generated");
            } catch (Exception error) {
                result.putString("rsa", failure(error));
            } finally {
                keyStore.deleteEntry(prefix + ".rsa");
            }
            try {
                KeyGenerator generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                generator.init(new KeyGenParameterSpec.Builder(
                    prefix + ".aes", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(false)
                    .build());
                SecretKey key = generator.generateKey();
                byte[] plain = "bilisail-synthetic-probe".getBytes(StandardCharsets.UTF_8);
                Cipher encrypt = Cipher.getInstance("AES/GCM/NoPadding");
                encrypt.init(Cipher.ENCRYPT_MODE, key);
                byte[] encrypted = encrypt.doFinal(plain);
                Cipher decrypt = Cipher.getInstance("AES/GCM/NoPadding");
                decrypt.init(Cipher.DECRYPT_MODE, keyStore.getKey(prefix + ".aes", null),
                    new GCMParameterSpec(128, encrypt.getIV()));
                result.putString("aes", Arrays.equals(plain, decrypt.doFinal(encrypted))
                    ? "round-trip-passed" : "round-trip-failed");
            } catch (Exception error) {
                result.putString("aes", failure(error));
            } finally {
                keyStore.deleteEntry(prefix + ".aes");
            }
        } catch (Exception error) {
            result.putString("probe", failure(error));
        }
        finish(0, result);
    }

    private void crossProcessProbe() {
        Bundle result = new Bundle();
        String phase = arguments.getString("phase", "");
        String nonce = arguments.getString("nonce", "");
        if (!nonce.matches("[0-9a-f]{32}")) {
            result.putString("probe", "invalid-nonce");
            finish(1, result);
            return;
        }
        String prefix = "bilisail.validation.cross." + nonce;
        SharedPreferences preferences = getTargetContext().getSharedPreferences(
            prefix, Context.MODE_PRIVATE);
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            if ("cleanup".equals(phase)) {
                keyStore.deleteEntry(prefix + ".aes");
                keyStore.deleteEntry(prefix + ".rsa");
                getTargetContext().deleteSharedPreferences(prefix);
                result.putString("cleanup", "ok");
            } else if ("cleanup-fixture".equals(phase)) {
                boolean removed = getTargetContext().getSharedPreferences(
                    "bilisail_e371_aes_v1", Context.MODE_PRIVATE).edit()
                    .remove("bilisail.validation.cross_process.active").commit();
                result.putString("fixture_cleanup", removed ? "ok" : "failed");
            } else if ("write".equals(phase)) {
                KeyGenerator aes = KeyGenerator.getInstance("AES", "AndroidKeyStore");
                aes.init(new KeyGenParameterSpec.Builder(prefix + ".aes", 3)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setUserAuthenticationRequired(false).build());
                Cipher aesCipher = Cipher.getInstance("AES/GCM/NoPadding");
                aesCipher.init(Cipher.ENCRYPT_MODE, aes.generateKey());
                byte[] encrypted = aesCipher.doFinal("synthetic-cross-process".getBytes(StandardCharsets.UTF_8));
                KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore");
                rsa.initialize(new KeyGenParameterSpec.Builder(prefix + ".rsa", 3)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setKeySize(2048).build());
                KeyPair pair = rsa.generateKeyPair();
                KeyGenerator wrapped = KeyGenerator.getInstance("AES");
                wrapped.init(256);
                Cipher rsaCipher = Cipher.getInstance("RSA/ECB/OAEPPadding", "AndroidKeyStoreBCWorkaround");
                rsaCipher.init(Cipher.WRAP_MODE, pair.getPublic(), new OAEPParameterSpec(
                    "SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT));
                byte[] wrappedBytes = rsaCipher.wrap(wrapped.generateKey());
                boolean saved = preferences.edit()
                    .putString("iv", Base64.encodeToString(aesCipher.getIV(), Base64.NO_WRAP))
                    .putString("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                    .putString("wrapped", Base64.encodeToString(wrappedBytes, Base64.NO_WRAP))
                    .commit();
                result.putString("write", saved ? "ok" : "failed");
            } else if ("read".equals(phase)) {
                try {
                    Cipher aesCipher = Cipher.getInstance("AES/GCM/NoPadding");
                    aesCipher.init(Cipher.DECRYPT_MODE, keyStore.getKey(prefix + ".aes", null),
                        new GCMParameterSpec(128, Base64.decode(preferences.getString("iv", ""), Base64.NO_WRAP)));
                    byte[] plain = aesCipher.doFinal(Base64.decode(preferences.getString("ciphertext", ""), Base64.NO_WRAP));
                    result.putString("aes", Arrays.equals(plain, "synthetic-cross-process".getBytes(StandardCharsets.UTF_8))
                        ? "cross-process-passed" : "cross-process-failed");
                } catch (Exception error) {
                    result.putString("aes", failure(error));
                }
                try {
                    Cipher rsaCipher = Cipher.getInstance("RSA/ECB/OAEPPadding", "AndroidKeyStoreBCWorkaround");
                    rsaCipher.init(Cipher.UNWRAP_MODE, keyStore.getKey(prefix + ".rsa", null), new OAEPParameterSpec(
                        "SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT));
                    rsaCipher.unwrap(Base64.decode(preferences.getString("wrapped", ""), Base64.NO_WRAP), "AES", Cipher.SECRET_KEY);
                    result.putString("rsa", "cross-process-passed");
                } catch (Exception error) {
                    result.putString("rsa", failure(error));
                }
            } else {
                result.putString("probe", "invalid-phase");
            }
        } catch (Exception error) {
            result.putString("probe", failure(error));
        }
        finish(0, result);
    }

    private static String failure(Throwable error) {
        StringBuilder description = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (description.length() > 0) description.append(" -> ");
            description.append(cause.getClass().getSimpleName());
            if (cause instanceof android.security.KeyStoreException) {
                description.append("(")
                    .append(((android.security.KeyStoreException) cause).getNumericErrorCode())
                    .append(")");
            }
        }
        return description.toString();
    }
}
