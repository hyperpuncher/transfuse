package dev.transfuse.app;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class UpdateJobService extends JobService {
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    @Override
    public boolean onStartJob(JobParameters params) {
        pool.execute(() -> {
            try {
                runSilentUpdates();
            } catch (Exception ignored) {
            } finally {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    private boolean isOnUnmeteredNetwork() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        Network active = cm.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    private void runSilentUpdates() throws Exception {
        if (!isOnUnmeteredNetwork()) return;
        String ghToken = "";
        String gistId = "";
        File syncFile = new File(getFilesDir(), "sync.json");
        if (syncFile.exists()) {
            try (InputStream is = new FileInputStream(syncFile)) {
                JSONObject sync = new JSONObject(HostBridge.readStream(is));
                ghToken = sync.optString("gist_token", "").trim();
                gistId = sync.optString("gist_id", "").trim();
            } catch (Exception ignored) {}
        }

        File packFile = new File(getFilesDir(), "pack.json");
        String packJson = "";
        long localTs = 0L;
        if (packFile.exists()) {
            try (InputStream is = new FileInputStream(packFile)) {
                packJson = HostBridge.readStream(is);
                localTs = new JSONObject(packJson).optLong("updated_at", 0L);
            } catch (Exception ignored) {}
        }

        // Pull newer pack from Gist before checking updates
        if (!ghToken.isEmpty() && !gistId.isEmpty()) {
            try {
                HttpURLConnection get = HostBridge.openConnection("https://api.github.com/gists/" + gistId, "GET");
                get.setRequestProperty("Accept", "application/vnd.github+json");
                get.setRequestProperty("Authorization", "Bearer " + ghToken);
                int code = get.getResponseCode();
                if (code >= 200 && code < 300) {
                    JSONObject gist = new JSONObject(HostBridge.readStream(get.getInputStream()));
                    JSONObject files = gist.optJSONObject("files");
                    String fname = files != null ? (files.has("transfuse.json") ? "transfuse.json" : (files.has("transfuse-pack.json") ? "transfuse-pack.json" : null)) : null;
                    if (fname != null) {
                        String remote = files.getJSONObject(fname).optString("content", "");
                        long remoteTs = new JSONObject(remote).optLong("updated_at", 0L);
                        if (remoteTs > localTs && !remote.isEmpty()) {
                            File tmp = new File(getFilesDir(), "pack.json.tmp");
                            try (FileOutputStream os = new FileOutputStream(tmp)) {
                                os.write(remote.getBytes(StandardCharsets.UTF_8));
                            }
                            tmp.renameTo(packFile);
                            packJson = remote;
                        }
                    }
                }
                get.disconnect();
            } catch (Exception ignored) {}
        }

        if (packJson.isEmpty()) return;
        JSONObject pack = new JSONObject(packJson);
        JSONArray apps = pack.optJSONArray("apps");
        if (apps == null) return;

        PackageManager pm = getPackageManager();
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.getJSONObject(i);
            String pkgId = app.optString("package_id", "");
            if (pkgId.isEmpty()) continue;

            // Only silently update apps where transfuse is the installer of record
            String installer = Build.VERSION.SDK_INT >= 30
                    ? pm.getInstallSourceInfo(pkgId).getInstallingPackageName()
                    : pm.getInstallerPackageName(pkgId);
            if (!getPackageName().equals(installer)) continue;

            PackageInfo pi;
            try {
                pi = pm.getPackageInfo(pkgId, 0);
            } catch (PackageManager.NameNotFoundException e) {
                continue;
            }
            String installedVer = pi.versionName != null ? pi.versionName : "";
            String repo = app.optString("repo", "");
            if (!repo.startsWith("github:")) continue;
            String slug = repo.substring("github:".length());
            HttpURLConnection conn = HostBridge.openConnection(
                    "https://api.github.com/repos/" + slug + "/releases?per_page=5", "GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            if (!ghToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + ghToken);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                conn.disconnect();
                continue;
            }
            String body = HostBridge.readStream(conn.getInputStream());
            conn.disconnect();

            JSONArray rels = new JSONArray(body);
            boolean allowPre = app.optBoolean("prerelease", false);
            for (int r = 0; r < rels.length(); r++) {
                JSONObject rel = rels.getJSONObject(r);
                if (rel.optBoolean("draft", false)) continue;
                if (rel.optBoolean("prerelease", false) && !allowPre) continue;
                String tag = rel.optString("tag_name", "");
                if (tag.isEmpty() || tag.equals(installedVer) || tag.equals("v" + installedVer)) break;

                JSONArray assets = rel.optJSONArray("assets");
                String bestUrl = pickArm64Apk(assets);
                if (bestUrl != null) {
                    File tmp = new File(getCacheDir(), "bg_" + pkgId + ".apk");
                    HostBridge.downloadToFile(bestUrl, tmp);
                    HostBridge.installApkFile(this, tmp, i, pkgId, tag);
                    tmp.delete();
                    break;
                }
            }
        }
    }

    private static String pickArm64Apk(JSONArray assets) {
        if (assets == null) return null;
        String bestUrl = null;
        int bestScore = -10000;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "").toLowerCase();
            String url = a.optString("browser_download_url", "");
            if (!name.endsWith(".apk") || url.isEmpty()) continue;
            if (name.contains("x86") || name.contains("amd64") || name.contains("mips")) continue;
            int score = 100;
            if (name.contains("arm64") || name.contains("aarch64") || name.contains("v8a")) score += 200;
            else if (name.contains("universal") || name.contains("all")) score += 120;
            else if (name.contains("armeabi") || name.contains("v7a")) score += 50;
            if (name.contains("foss") || name.contains("fdroid")) score += 30;
            if (name.contains("debug") || name.contains("wear") || name.contains("tv") || name.contains("automotive")) score -= 200;
            if (score > bestScore) {
                bestScore = score;
                bestUrl = url;
            }
        }
        return bestUrl;
    }
}
