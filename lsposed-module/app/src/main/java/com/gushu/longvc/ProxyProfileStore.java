package com.gushu.longvc;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;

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

        boolean sameNode(Saved other) {
            ProxyProfile a = profile, b = other.profile;
            return a.protocol() == b.protocol() && a.server().equals(b.server()) && a.port() == b.port()
                    && a.user().equals(b.user()) && a.secret().equals(b.secret())
                    && a.certificateName().equals(b.certificateName());
        }

        boolean sameConfiguration(Saved other) {
            return sameNode(other) && profile.dns == other.profile.dns
                    && url.equals(other.url) && monitor == other.monitor;
        }
    }

    record Active(String session, Saved node, ProxyDns resolver) {}

    private static final String PROVIDER = "AndroidKeyStore";
    private static final String ALIAS = "longvc_proxy_profile_v1";
    private static final String VALUE = "profile";
    private static final String ACTIVE = "active";
    private static final int MAX_ENVELOPE = 512_000;
    private static final int VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SharedPreferences storage;
    private final byte[] context;

    ProxyProfileStore(Context application) {
        storage = application.getSharedPreferences("proxy_profiles", Context.MODE_PRIVATE);
        context = (application.getPackageName() + "/" + ALIAS).getBytes(StandardCharsets.UTF_8);
    }

    synchronized List<Saved> load() throws Exception {
        JSONObject saved = read(VALUE);
        if (saved == null) return List.of();
        JSONArray nodes = saved.optJSONArray("nodes");
        if (nodes == null) return List.of(parse(saved));
        List<Saved> result = new ArrayList<>();
        for (int i = 0; i < nodes.length(); i++) result.add(parse(nodes.getJSONObject(i)));
        return List.copyOf(result);
    }

    synchronized void save(Saved saved) throws Exception {
        List<Saved> nodes = new ArrayList<>(load());
        nodes.removeIf(saved::sameNode);
        nodes.add(0, saved);
        writeNodes(nodes);
    }

    synchronized void forget(Saved saved) throws Exception {
        if (saved == null) {
            remove(VALUE);
            return;
        }
        List<Saved> nodes = new ArrayList<>(load());
        nodes.removeIf(saved::sameNode);
        writeNodes(nodes);
    }

    synchronized Active active() throws Exception {
        JSONObject value = read(ACTIVE);
        if (value == null) return null;
        String resolver = value.optString("resolver", "");
        return new Active(value.getString("session"), parse(value.getJSONObject("node")),
                resolver.isEmpty() ? null : ProxyDns.valueOf(resolver));
    }

    boolean hasActiveSnapshot() {
        return storage.contains(ACTIVE);
    }

    synchronized void saveActive(String session, Saved node, ProxyDns resolver) throws Exception {
        write(ACTIVE, new JSONObject().put("session", session).put("node", serialize(node))
                .put("resolver", resolver.name()));
    }

    synchronized void clearActive() throws IOException {
        remove(ACTIVE);
    }

    private void writeNodes(List<Saved> nodes) throws Exception {
        if (nodes.isEmpty()) {
            remove(VALUE);
            return;
        }
        JSONArray array = new JSONArray();
        for (Saved node : nodes) array.put(serialize(node));
        write(VALUE, new JSONObject().put("nodes", array));
    }

    private void remove(String field) throws IOException {
        if (!storage.edit().remove(field).commit()) throw new IOException("Proxy profile removal failed");
    }

    private static Saved parse(JSONObject row) throws Exception {
        ProxyProfile profile = new ProxyProfile(ProxyProfile.Protocol.valueOf(row.getString("protocol")),
                row.getString("host"), row.getString("port"), row.getString("user"), row.getString("password"),
                row.getString("certificate"), ProxyDns.valueOf(row.getString("dns")));
        return new Saved(profile, row.getString("url"), row.getBoolean("monitor"));
    }

    private JSONObject read(String field) throws Exception {
        String value = storage.getString(field, null);
        if (value == null) return null;
        if (value.length() > MAX_ENVELOPE) throw new GeneralSecurityException("Proxy profile size");
        byte[] envelope = Base64.decode(value, Base64.NO_WRAP);
        if (envelope.length <= 1 + NONCE_BYTES + TAG_BITS / 8 || envelope[0] != VERSION) {
            throw new GeneralSecurityException("Proxy profile version");
        }
        Cipher cipher = cipher();
        cipher.init(Cipher.DECRYPT_MODE, key(store(), false), new GCMParameterSpec(TAG_BITS, envelope, 1, NONCE_BYTES));
        authenticateField(cipher, field);
        byte[] plain = cipher.doFinal(envelope, 1 + NONCE_BYTES, envelope.length - 1 - NONCE_BYTES);
        try {
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static JSONObject serialize(Saved saved) throws Exception {
        ProxyProfile profile = saved.profile();
        return new JSONObject().put("protocol", profile.protocol().name()).put("host", profile.server())
                .put("port", Integer.toString(profile.port())).put("user", profile.user()).put("password", profile.secret())
                .put("certificate", profile.certificateName()).put("dns", profile.dns.name())
                .put("url", saved.url()).put("monitor", saved.monitor());
    }

    private void write(String field, JSONObject row) throws Exception {
        byte[] plain = row.toString().getBytes(StandardCharsets.UTF_8);
        try {
            Cipher cipher = cipher();
            cipher.init(Cipher.ENCRYPT_MODE, key(store(), true));
            authenticateField(cipher, field);
            byte[] nonce = cipher.getIV();
            if (nonce.length != NONCE_BYTES) throw new GeneralSecurityException("Unexpected nonce length");
            byte[] sealed = cipher.doFinal(plain);
            byte[] envelope = ByteBuffer.allocate(1 + nonce.length + sealed.length)
                    .put((byte) VERSION).put(nonce).put(sealed).array();
            String encoded = Base64.encodeToString(envelope, Base64.NO_WRAP);
            if (encoded.length() > MAX_ENVELOPE || !storage.edit().putString(field, encoded).commit()) {
                throw new IOException("Proxy profile write failed");
            }
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private void authenticateField(Cipher cipher, String field) {
        cipher.updateAAD(context);
        // Keep the saved profile compatible with the earlier single-node format.
        if (!VALUE.equals(field)) cipher.updateAAD(field.getBytes(StandardCharsets.US_ASCII));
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
