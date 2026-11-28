package com.gushu.longvc;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class ProxyProfileStore {
    record Saved(ProxyProfile profile, String url, boolean monitor) {
        Saved {
            url = url.isEmpty() && !monitor ? "" : ProxyProfile.testUrl(url);
        }

        @Override public String toString() { return "SavedProxyProfile"; }
    }

    private static final String PROVIDER = "AndroidKeyStore";
    private static final String ALIAS = "longvc_proxy_profile_v1";
    private static final String VALUE = "profile";
    private static final int VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SharedPreferences storage;
    private final byte[] context;

    ProxyProfileStore(Context application) {
        storage = application.getSharedPreferences("proxy_profiles", Context.MODE_PRIVATE);
        context = (application.getPackageName() + "/" + ALIAS).getBytes(StandardCharsets.UTF_8);
    }

    Saved load() throws Exception {
        String value = storage.getString(VALUE, null);
        if (value == null) return null;
        if (value.length() > 24_000) throw new GeneralSecurityException("Proxy profile size");
        byte[] envelope = Base64.decode(value, Base64.NO_WRAP);
        if (envelope.length <= 1 + NONCE_BYTES + TAG_BITS / 8 || envelope[0] != VERSION) {
            throw new GeneralSecurityException("Proxy profile version");
        }
        Cipher cipher = cipher();
        cipher.init(Cipher.DECRYPT_MODE, key(store(), false), new GCMParameterSpec(TAG_BITS, envelope, 1, NONCE_BYTES));
        cipher.updateAAD(context);
        byte[] plain = cipher.doFinal(envelope, 1 + NONCE_BYTES, envelope.length - 1 - NONCE_BYTES);
        try {
            JSONObject row = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            ProxyProfile profile = new ProxyProfile(ProxyProfile.Protocol.valueOf(row.getString("protocol")),
                    row.getString("host"), row.getString("port"), row.getString("user"), row.getString("password"),
                    row.getString("certificate"), ProxyDns.valueOf(row.getString("dns")));
            return new Saved(profile, row.getString("url"), row.getBoolean("monitor"));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    void save(Saved saved) throws Exception {
        ProxyProfile profile = saved.profile();
        byte[] plain = new JSONObject().put("protocol", profile.protocol().name()).put("host", profile.server())
                .put("port", Integer.toString(profile.port())).put("user", profile.user()).put("password", profile.secret())
                .put("certificate", profile.certificateName()).put("dns", profile.dns.name())
                .put("url", saved.url()).put("monitor", saved.monitor()).toString().getBytes(StandardCharsets.UTF_8);
        try {
            Cipher cipher = cipher();
            cipher.init(Cipher.ENCRYPT_MODE, key(store(), true));
            cipher.updateAAD(context);
            byte[] nonce = cipher.getIV();
            if (nonce.length != NONCE_BYTES) throw new GeneralSecurityException("Unexpected nonce length");
            byte[] sealed = cipher.doFinal(plain);
            byte[] envelope = ByteBuffer.allocate(1 + nonce.length + sealed.length)
                    .put((byte) VERSION).put(nonce).put(sealed).array();
            if (!storage.edit().putString(VALUE, Base64.encodeToString(envelope, Base64.NO_WRAP)).commit()) {
                throw new IOException("Proxy profile write failed");
            }
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    void forget() throws Exception {
        store().deleteEntry(ALIAS);
        if (!storage.edit().remove(VALUE).commit()) throw new IOException("Proxy profile removal failed");
    }

    private static Cipher cipher() throws GeneralSecurityException {
        return Cipher.getInstance("AES/GCM/NoPadding");
    }

    private static KeyStore store() throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(PROVIDER);
        keyStore.load(null);
        return keyStore;
    }

    private static SecretKey key(KeyStore keyStore, boolean create) throws GeneralSecurityException {
        if (keyStore.getKey(ALIAS, null) instanceof SecretKey existing) return existing;
        if (!create) throw new GeneralSecurityException("Proxy profile key missing");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }
}
