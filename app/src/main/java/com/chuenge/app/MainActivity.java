
package com.chuenge.app;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.*;
import android.content.*;
import android.net.Uri;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.security.keystore.KeyProperties;
import android.security.keystore.KeyGenParameterSpec;
import android.util.Base64;
import android.widget.Toast;

import java.io.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.*;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> uploadCallback;
    private static final int PICK_FILE = 1001;
    private static final int VAULT_PICK = 1002;
    private boolean unlocked = false;
    private SecretKey vaultKey;
    private File vaultDir;
    private android.content.SharedPreferences prefs;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("vault_settings", MODE_PRIVATE);
        vaultDir = new File(getFilesDir(), "private_vault");
        if (!vaultDir.exists()) vaultDir.mkdirs();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v,
                ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (uploadCallback != null)
                    uploadCallback.onReceiveValue(null);
                uploadCallback = cb;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(i, PICK_FILE);
                } catch (Exception e) {
                    uploadCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "ChueNge");
        web.setBackgroundColor(0xff07110d);
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    private SecretKey getKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        String alias = "ChueNgeVaultAES";
        if (ks.containsAlias(alias))
            return (SecretKey) ks.getKey(alias, null);

        KeyGenerator kg = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT |
            KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(
                KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build());
        return kg.generateKey();
    }

    private String pinHash(String pin, byte[] salt)
        throws Exception {
        PBEKeySpec spec = new PBEKeySpec(
            pin.toCharArray(), salt, 150000, 256);
        SecretKeyFactory f = SecretKeyFactory.getInstance(
            "PBKDF2WithHmacSHA256");
        byte[] hash = f.generateSecret(spec).getEncoded();
        spec.clearPassword();
        return Base64.encodeToString(hash, Base64.NO_WRAP);
    }

    private JSONArray items() throws Exception {
        return new JSONArray(prefs.getString("items", "[]"));
    }

    private void saveItems(JSONArray a) {
        prefs.edit().putString("items", a.toString()).apply();
    }

    private void send(String js) {
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private void toast(String msg) {
        runOnUiThread(() ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private void importFile(Uri uri) {
        try {
            if (!unlocked || vaultKey == null)
                throw new Exception("Vault ကို အရင်ဖွင့်ပါ");

            String id = "file_" + UUID.randomUUID();
            String mime = getContentResolver().getType(uri);
            if (mime == null) mime = "application/octet-stream";

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new Exception("ဖိုင်ဖတ်မရပါ");
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) != -1) {
                    if (buffer.size() + n > 25 * 1024 * 1024)
                        throw new Exception("ဖိုင်အရွယ်အစား 25 MB ထက် မကျော်ရပါ");
                    buffer.write(b, 0, n);
                }
            }

            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, vaultKey,
                new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(buffer.toByteArray());

            File out = new File(vaultDir, id + ".bin");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(iv);
                fos.write(encrypted);
            }

            String displayName = "Vault file";
            try (Cursor c = getContentResolver().query(
                uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) displayName = c.getString(idx);
                }
            }

            JSONArray a = items();
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("name", displayName);
            item.put("mime", mime);
            item.put("size", buffer.size());
            a.put(item);
            saveItems(a);
            send("vaultImported(true)");
        } catch (Exception e) {
            send("vaultImported(false)");
            toast(e.getMessage() == null ? "ဖိုင်သိမ်းမရပါ" : e.getMessage());
        }
    }

    public class Bridge {
        @JavascriptInterface
        public boolean hasVaultPin() {
            return prefs.contains("pin_hash");
        }

        @JavascriptInterface
        public boolean setVaultPin(String pin) {
            try {
                if (pin == null || !pin.matches("[0-9]{4,12}"))
                    return false;
                if (prefs.contains("pin_hash")) return false;

                byte[] salt = new byte[16];
                new SecureRandom().nextBytes(salt);
                prefs.edit()
                    .putString("pin_salt",
                        Base64.encodeToString(salt, Base64.NO_WRAP))
                    .putString("pin_hash", pinHash(pin, salt))
                    .apply();

                vaultKey = getKey();
                unlocked = true;
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean unlockVault(String pin) {
            try {
                if (pin == null || !prefs.contains("pin_hash"))
                    return false;
                byte[] salt = Base64.decode(
                    prefs.getString("pin_salt", ""), Base64.NO_WRAP);
                String hash = pinHash(pin, salt);
                String saved = prefs.getString("pin_hash", "");
                if (!MessageDigest.isEqual(
                    hash.getBytes("UTF-8"), saved.getBytes("UTF-8")))
                    return false;

                vaultKey = getKey();
                unlocked = true;
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void lockVault() {
            unlocked = false;
            vaultKey = null;
        }

        @JavascriptInterface
        public void pickVaultFile() {
            if (!unlocked) {
                toast("Vault ကို အရင်ဖွင့်ပါ");
                return;
            }
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(i, VAULT_PICK);
                } catch (Exception e) {
                    toast("ဖိုင်ရွေးမရပါ");
                }
            });
        }

        @JavascriptInterface
        public String getVaultItems() {
            try {
                return unlocked ? items().toString() : "[]";
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public String previewVaultItem(String id) {
            try {
                if (!unlocked || id == null ||
                    !id.matches("file_[a-f0-9\\-]+")) return "";

                File f = new File(vaultDir, id + ".bin");
                if (!f.exists() || f.length() < 13 ||
                    f.length() > 26L * 1024 * 1024) return "";

                byte[] all = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) {
                    int pos = 0, n;
                    while (pos < all.length &&
                        (n = in.read(all, pos, all.length - pos)) > 0)
                        pos += n;
                    if (pos != all.length) return "";
                }

                byte[] iv = Arrays.copyOfRange(all, 0, 12);
                byte[] encrypted = Arrays.copyOfRange(all, 12, all.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, vaultKey,
                    new GCMParameterSpec(128, iv));
                byte[] plain = cipher.doFinal(encrypted);

                String mime = "application/octet-stream";
                JSONArray a = items();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    if (id.equals(o.getString("id"))) {
                        mime = o.optString("mime", mime);
                        break;
                    }
                }

                JSONObject result = new JSONObject();
                result.put("mime", mime);
                result.put("data", Base64.encodeToString(
                    plain, Base64.NO_WRAP));
                return result.toString();
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean deleteVaultItem(String id) {
            try {
                if (!unlocked || id == null ||
                    !id.matches("file_[a-f0-9\\-]+")) return false;

                File f = new File(vaultDir, id + ".bin");
                if (f.exists() && !f.delete()) return false;

                JSONArray old = items();
                JSONArray fresh = new JSONArray();
                for (int i = 0; i < old.length(); i++) {
                    JSONObject o = old.getJSONObject(i);
                    if (!id.equals(o.getString("id"))) fresh.put(o);
                }
                saveItems(fresh);
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode,
        int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == VAULT_PICK && resultCode == RESULT_OK
            && data != null && data.getData() != null) {
            importFile(data.getData());
        }

        if (requestCode == PICK_FILE && uploadCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    result = new Uri[count];
                    for (int i = 0; i < count; i++)
                        result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            uploadCallback.onReceiveValue(result);
            uploadCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }
}
