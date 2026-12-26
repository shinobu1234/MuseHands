package com.shinobu.musehands;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/**
 * 自己更新の入口。同一パッケージ・同一署名・現在以上の versionCode の APK だけ、
 * Android のインストーラ確認画面を開く。更新ボタン自体は押さない。
 */
public final class SelfUpdate {
    private SelfUpdate() {}

    /** cache に届いている APK 1つ。 */
    static final class Candidate {
        final File file;
        final String versionName;
        Candidate(File file, String versionName) {
            this.file = file;
            this.versionName = versionName;
        }
    }

    /** cache にある、このアプリの今より新しい版。いくつかあれば一番新しい版。なければ null。 */
    static Candidate newestDownloaded(Context c) {
        try {
            PackageManager pm = c.getPackageManager();
            long bestCode = versionCodeOf(pm.getPackageInfo(c.getPackageName(), 0));
            Candidate best = null;
            File[] files = FileStore.cacheDir(c).listFiles();
            if (files == null) return null;
            for (File f : files) {
                if (!f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) continue;
                PackageInfo info = pm.getPackageArchiveInfo(f.getAbsolutePath(), 0);
                if (info == null || !c.getPackageName().equals(info.packageName)) continue;
                long code = versionCodeOf(info);
                if (code <= bestCode) continue;
                bestCode = code;
                best = new Candidate(f, info.versionName != null ? info.versionName : "" + code);
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    public static JSONObject install(Context c, String dest, String name, boolean allowOther) throws Exception {
        JSONObject o = new JSONObject();
        o.put("name", name);
        o.put("dest", dest);

        PackageManager pm = c.getPackageManager();
        PackageInfo current = pm.getPackageInfo(c.getPackageName(), signingFlags());
        long currentCode = versionCodeOf(current);
        o.put("package", c.getPackageName());
        o.put("currentVersionCode", currentCode);
        o.put("currentVersionName", current.versionName != null ? current.versionName : "");

        File tmp = FileStore.copyToTempFile(c, dest, name);
        if (tmp == null) {
            o.put("ok", false);
            o.put("error", "not_found");
            return o;
        }
        try {
            o.put("sha256", FileStore.sha256OfFile(tmp));
            o.put("size", tmp.length());

            PackageInfo archive = pm.getPackageArchiveInfo(tmp.getAbsolutePath(), signingFlags());
            if (archive == null) {
                o.put("ok", false);
                o.put("error", "parse_failed");
                return o;
            }
            long newCode = versionCodeOf(archive);
            o.put("newPackage", archive.packageName != null ? archive.packageName : "");
            o.put("newVersionCode", newCode);
            o.put("newVersionName", archive.versionName != null ? archive.versionName : "");

            if (!allowOther && !c.getPackageName().equals(archive.packageName)) {
                o.put("ok", false);
                o.put("error", "package_mismatch");
                return o;
            }
            if (!allowOther && newCode < currentCode) {
                o.put("ok", false);
                o.put("error", "downgrade");
                return o;
            }
            Set<String> currentSigs = signatureHashes(current);
            Set<String> newSigs = signatureHashes(archive);
            o.put("signatureMatch", !currentSigs.isEmpty() && currentSigs.equals(newSigs));
            if (currentSigs.isEmpty() || !currentSigs.equals(newSigs)) {
                o.put("ok", false);
                o.put("error", "signature_mismatch");
                return o;
            }
            o.put("sameVersion", newCode == currentCode);

            boolean canInstall = Build.VERSION.SDK_INT < 26 || pm.canRequestPackageInstalls();
            o.put("canRequestPackageInstalls", canInstall);
            if (!canInstall) {
                boolean opened = false;
                try {
                    Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + c.getPackageName()));
                    settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(settings);
                    opened = true;
                } catch (Exception ignored) {}
                o.put("ok", false);
                o.put("error", "install_permission_required");
                o.put("settingsOpened", opened);
                o.put("settingsAction", Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                return o;
            }

            // 解析に使った cache コピーを content URI でインストーラへ渡す。
            // 元ファイルが downloads でも、読み取り許可の経路を1つに揃える。
            File shared = new File(FileStore.cacheDir(c), name);
            try (java.io.InputStream in = new java.io.FileInputStream(tmp);
                 java.io.OutputStream out = new java.io.FileOutputStream(shared, false)) {
                FileStore.copyStream(in, out);
            }
            Uri uri = FileStore.providerUri(FileStore.DEST_CACHE, name);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setClipData(ClipData.newUri(c.getContentResolver(), name, uri));
            c.startActivity(intent);

            o.put("ok", true);
            o.put("installerOpened", true);
            o.put("uri", uri.toString());
            return o;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static int signingFlags() {
        return Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;
    }

    private static long versionCodeOf(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
        return info.versionCode;
    }

    private static Set<String> signatureHashes(PackageInfo info) {
        Set<String> hashes = new HashSet<>();
        try {
            Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28) {
                SigningInfo signing = info.signingInfo;
                if (signing != null) {
                    sigs = signing.hasMultipleSigners()
                            ? signing.getApkContentsSigners()
                            : signing.getSigningCertificateHistory();
                }
            } else {
                sigs = info.signatures;
            }
            if (sigs != null) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                for (Signature s : sigs) {
                    if (s != null) hashes.add(FileStore.hex(md.digest(s.toByteArray())));
                }
            }
        } catch (Exception ignored) {}
        return hashes;
    }
}
