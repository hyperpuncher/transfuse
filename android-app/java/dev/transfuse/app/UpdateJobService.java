package dev.transfuse.app;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

public final class UpdateJobService extends JobService {
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private volatile Future<?> runningJob;

    @Override
    public boolean onStartJob(JobParameters params) {
        runningJob = pool.submit(() -> {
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
        Future<?> f = runningJob;
        if (f != null) f.cancel(true);
        return true;
    }

    @Override
    public void onDestroy() {
        Future<?> f = runningJob;
        if (f != null) f.cancel(true);
        pool.shutdownNow();
        super.onDestroy();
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
            if (Thread.currentThread().isInterrupted()) return;
            JSONObject app = apps.optJSONObject(i);
            if (app == null) continue;
            String pkgId = app.optString("package_id", "");
            if (pkgId.isEmpty()) continue;

            PackageInfo pi;
            String installer;
            try {
                pi = pm.getPackageInfo(pkgId, 0);
                installer = Build.VERSION.SDK_INT >= 30
                        ? pm.getInstallSourceInfo(pkgId).getInstallingPackageName()
                        : pm.getInstallerPackageName(pkgId);
            } catch (PackageManager.NameNotFoundException e) {
                continue;
            }
            // Only silently update apps where transfuse is the installer of record
            if (!getPackageName().equals(installer)) continue;

            String installedVer = pi.versionName != null ? pi.versionName : "";
            String repo = app.optString("repo", "").trim();
            if (repo.isEmpty()) continue;

            String filter = app.optString("filter", "");
            String titleFilter = app.optString("title_filter", "");
            boolean allowPre = app.optBoolean("prerelease", false);

            try {
                Candidate best = findUpdate(repo, installedVer, filter, titleFilter, allowPre, ghToken);
                if (best != null && !Thread.currentThread().isInterrupted()) {
                    File tmp = new File(getCacheDir(), "bg_" + pkgId + ".apk");
                    try {
                        HostBridge.downloadToFile(best.url, tmp);
                        HostBridge.installApkFile(this, tmp, i, pkgId, best.tag);
                    } finally {
                        tmp.delete();
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    private static final class Candidate {
        final String tag;
        final String url;
        Candidate(String tag, String url) {
            this.tag = tag;
            this.url = url;
        }
    }

    private static Candidate findUpdate(String repo, String installedVer, String filter, String titleFilter, boolean allowPre, String ghToken) throws Exception {
        String apiUrl;
        String kind;
        if (repo.startsWith("fdroid:")) {
            kind = "fdroid";
            String pkg = repo.substring("fdroid:".length());
            apiUrl = "https://f-droid.org/api/v1/packages/" + pkg;
        } else if (repo.startsWith("gitlab:")) {
            kind = "gitlab";
            String slug = repo.substring("gitlab:".length());
            apiUrl = "https://gitlab.com/api/v4/projects/" + URLEncoder.encode(slug, "UTF-8") + "/releases?per_page=5";
        } else if (repo.startsWith("forgejo:")) {
            kind = "forgejo";
            String rest = repo.substring("forgejo:".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            String host = rest.substring(0, slash);
            String slug = rest.substring(slash + 1);
            apiUrl = "https://" + host + "/api/v1/repos/" + slug + "/releases?limit=5";
        } else if (repo.startsWith("codeberg:")) {
            kind = "forgejo";
            String slug = repo.substring("codeberg:".length());
            apiUrl = "https://codeberg.org/api/v1/repos/" + slug + "/releases?limit=5";
        } else {
            kind = "github";
            String slug = repo;
            if (slug.startsWith("github:")) slug = slug.substring("github:".length());
            else if (slug.startsWith("https://github.com/")) slug = slug.substring("https://github.com/".length());
            if (slug.endsWith("/")) slug = slug.substring(0, slug.length() - 1);
            if (!slug.contains("/")) return null;
            apiUrl = "https://api.github.com/repos/" + slug + "/releases?per_page=5";
        }

        HttpURLConnection conn = HostBridge.openConnection(apiUrl, "GET");
        if ("github".equals(kind)) {
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            if (!ghToken.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + ghToken);
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            return null;
        }
        String body = HostBridge.readStream(conn.getInputStream());
        conn.disconnect();

        if ("fdroid".equals(kind)) {
            JSONObject obj = new JSONObject(body);
            String pkg = obj.optString("packageName", "");
            long suggested = obj.optLong("suggestedVersionCode", 0L);
            JSONArray pkgs = obj.optJSONArray("packages");
            if (pkg.isEmpty() || pkgs == null || pkgs.length() == 0) return null;
            JSONObject chosen = pkgs.optJSONObject(0);
            for (int i = 0; i < pkgs.length(); i++) {
                JSONObject p = pkgs.optJSONObject(i);
                if (p != null && p.optLong("versionCode", -1L) == suggested) {
                    chosen = p;
                    break;
                }
            }
            if (chosen == null) return null;
            String ver = chosen.optString("versionName", "");
            long vc = chosen.optLong("versionCode", 0L);
            if (ver.isEmpty() || vc <= 0 || !isNewerVersion(ver, installedVer)) return null;
            return new Candidate(ver, "https://f-droid.org/repo/" + pkg + "_" + vc + ".apk");
        }

        JSONArray rels = new JSONArray(body);
        for (int r = 0; r < rels.length(); r++) {
            JSONObject rel = rels.optJSONObject(r);
            if (rel == null) continue;
            if (rel.optBoolean("draft", false)) continue;
            if (rel.optBoolean("prerelease", false) && !allowPre) continue;
            String tag = rel.optString("tag_name", "");
            String title = rel.optString("name", tag);
            if (!matchesFilter(titleFilter, tag) && !matchesFilter(titleFilter, title)) continue;
            if (tag.isEmpty() || !isNewerVersion(tag, installedVer)) continue;

            JSONArray assets;
            String urlKey;
            if ("gitlab".equals(kind)) {
                JSONObject aObj = rel.optJSONObject("assets");
                assets = aObj != null ? aObj.optJSONArray("links") : null;
                urlKey = "direct_asset_url";
            } else {
                assets = rel.optJSONArray("assets");
                urlKey = "browser_download_url";
            }
            String bestUrl = pickArm64Apk(assets, urlKey, filter);
            if (bestUrl != null) return new Candidate(tag, bestUrl);
        }
        return null;
    }

    private static boolean matchesFilter(String pattern, String text) {
        if (pattern == null || pattern.isEmpty()) return true;
        if (text == null) return false;
        try {
            return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(text).find();
        } catch (Exception e) {
            return text.toLowerCase(Locale.ROOT).contains(pattern.toLowerCase(Locale.ROOT));
        }
    }

    private static boolean isNewerVersion(String latest, String installed) {
        if (latest == null || latest.isEmpty()) return false;
        if (installed == null || installed.isEmpty()) return true;
        List<Long> a = parseVersionNums(latest);
        List<Long> b = parseVersionNums(installed);
        int n = Math.max(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            long va = i < a.size() ? a.get(i) : 0L;
            long vb = i < b.size() ? b.get(i) : 0L;
            if (va != vb) return va > vb;
        }
        return false;
    }

    private static List<Long> parseVersionNums(String s) {
        List<Long> out = new ArrayList<>();
        long cur = 0L;
        boolean inNum = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                cur = cur * 10L + (c - '0');
                inNum = true;
            } else if (inNum) {
                out.add(cur);
                cur = 0L;
                inNum = false;
            }
        }
        if (inNum) out.add(cur);
        return out;
    }

    private static String pickArm64Apk(JSONArray assets, String urlKey, String filter) {
        if (assets == null) return null;
        String bestUrl = null;
        int bestScore = -10000;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String rawName = a.optString("name", "");
            String name = rawName.toLowerCase(Locale.ROOT);
            String url = a.optString(urlKey, "");
            if (url.isEmpty() && !"url".equals(urlKey)) url = a.optString("url", "");
            if (!name.endsWith(".apk") || url.isEmpty()) continue;
            if (!matchesFilter(filter, rawName)) continue;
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
