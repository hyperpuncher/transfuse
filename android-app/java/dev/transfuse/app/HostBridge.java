package dev.transfuse.app;

import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import org.bloodlang.ui.BloodView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URLEncoder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HostBridge {
    private static final int ACT_INIT = 1;
    private static final int ACT_SAVE_PACK = 2;
    private static final int ACT_SAVE_SYNC = 3;
    private static final int ACT_FETCH_RELEASE = 4;
    private static final int ACT_INSTALL_APK = 5;
    private static final int ACT_EXPORT_PACK = 6;
    private static final int ACT_IMPORT_PACK = 7;
    private static final int ACT_GIST_SYNC = 8;
    private static final int ACT_SCHEDULE_BG = 9;
    private static final int ACT_SEARCH_APPS = 10;
    private static final int ACT_PREVIEW_RELEASE = 11;
    private static final int ACT_OPEN_URL = 12;
    private static final int ACT_HAPTIC = 13;
    private static final int ACT_REFRESH_INSTALLED = 14;
    private static final int ACT_LAUNCH_APP = 15;

    private static final int EV_INIT_DATA = 100;
    private static final int EV_INSTALLED_VERSIONS = 101;
    private static final int EV_RELEASE_RESULT = 102;
    private static final int EV_INSTALL_STATUS = 103;
    private static final int EV_IMPORT_RESULT = 104;
    private static final int EV_GIST_RESULT = 105;
    private static final int EV_TOAST = 106;
    private static final int EV_SEARCH_RESULTS = 107;
    private static final int EV_PREVIEW_RESULT = 108;
    private static final int EV_APP_ICON = 109;
    private static final int EV_THEME = 110;
    private static final int EV_TV_MODE = 111;
    private static final int EV_DPAD = 112;

    private static final int JOB_ID = 7001;
    private static volatile HostBridge activeInstance;

    public static native void nativeBind(HostBridge bridge);

    public static void setActive(HostBridge b) { activeInstance = b; }
    public static HostBridge getActive() { return activeInstance; }

    private final MainActivity activity;
    private final BloodView view;
    private static final class PendingCommit {
        final File apkFile;
        final int idx;
        final String pkgId;
        final String verName;
        PendingCommit(File apkFile, int idx, String pkgId, String verName) {
            this.apkFile = apkFile;
            this.idx = idx;
            this.pkgId = pkgId;
            this.verName = verName;
        }
    }

    private final ExecutorService io = Executors.newFixedThreadPool(4);
    private final ArrayDeque<PendingCommit> commitQueue = new ArrayDeque<>();
    private final Map<Integer, String> pushedIcons = new HashMap<>();
    private boolean commitInFlight = false;
    private volatile String cachedGithubToken = "";
    private volatile String cachedPackJson = "";

    public HostBridge(MainActivity activity, BloodView view) {
        this.activity = activity;
        this.view = view;
    }

    public void shutdown() {
        synchronized (commitQueue) {
            while (!commitQueue.isEmpty()) {
                commitQueue.poll().apkFile.delete();
            }
            commitInFlight = false;
        }
        io.shutdownNow();
    }

    // Called from C JNI (transfuse_bridge.c)
    public void onAction(int code, byte[] data) {
        String payload = data != null ? new String(data, StandardCharsets.UTF_8) : "";
        switch (code) {
            case ACT_INIT:
                io.execute(this::handleInit);
                break;
            case ACT_SAVE_PACK:
                cachedPackJson = payload;
                io.execute(() -> writeFile("pack.json", payload));
                break;
            case ACT_SAVE_SYNC:
                io.execute(() -> {
                    writeFile("sync.json", payload);
                    updateCachedToken(payload);
                });
                break;
            case ACT_FETCH_RELEASE:
                io.execute(() -> handleFetchRelease(payload));
                break;
            case ACT_INSTALL_APK:
                io.execute(() -> handleInstallApk(payload));
                break;
            case ACT_EXPORT_PACK:
                activity.launchExportPicker(payload);
                break;
            case ACT_IMPORT_PACK:
                activity.launchImportPicker();
                break;
            case ACT_GIST_SYNC:
                io.execute(() -> handleGistSync(payload));
                break;
            case ACT_SCHEDULE_BG:
                io.execute(() -> scheduleBackgroundJob(payload));
                break;
            case ACT_SEARCH_APPS:
                io.execute(() -> handleSearchApps(payload));
                break;
            case ACT_PREVIEW_RELEASE:
                io.execute(() -> handlePreviewRelease(payload));
                break;
            case ACT_OPEN_URL:
                activity.runOnUiThread(() -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(payload));
                        activity.startActivity(i);
                    } catch (Exception ignored) {}
                });
                break;
            case ACT_HAPTIC:
                activity.runOnUiThread(() -> view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS));
                break;
            case ACT_REFRESH_INSTALLED:
                refreshInstalledVersions("force".equals(payload));
                break;
            case ACT_LAUNCH_APP:
                activity.runOnUiThread(() -> {
                    try {
                        PackageManager pm = activity.getPackageManager();
                        Intent li = pm.getLeanbackLaunchIntentForPackage(payload);
                        if (li == null) li = pm.getLaunchIntentForPackage(payload);
                        if (li != null) activity.startActivity(li);
                    } catch (Exception ignored) {}
                });
                break;
            default:
                break;
        }
    }

    private void updateCachedToken(String syncJson) {
        try {
            JSONObject obj = new JSONObject(syncJson);
            cachedGithubToken = obj.optString("gist_token", "");
        } catch (Exception ignored) {}
    }

    private void handleInit() {
        try {
            activity.runOnUiThread(() -> activity.syncSystemTheme());
            String packJson = readFile("pack.json");
            cachedPackJson = packJson;
            String syncJson = readFile("sync.json");
            updateCachedToken(syncJson);

            StringBuilder abis = new StringBuilder();
            String[] supported = Build.SUPPORTED_ABIS;
            for (int i = 0; i < supported.length; i++) {
                if (i > 0) abis.append(',');
                abis.append(supported[i]);
            }

            JSONObject init = new JSONObject();
            init.put("abis", abis.toString());
            init.put("is_tv", activity.isTvMode());
            init.put("pack_json", packJson);
            init.put("sync_json", syncJson);
            init.put("now_sec", System.currentTimeMillis() / 1000L);
            postJson(EV_INIT_DATA, init);

            refreshInstalledVersions(true);
        } catch (Exception e) {
            postToast("init error: " + e.getMessage());
        }
    }

    public void refreshInstalledVersions() {
        refreshInstalledVersions(false);
    }

    public void refreshInstalledVersions(boolean forceIcons) {
        io.execute(() -> {
            try {
                PackageManager pm = activity.getPackageManager();
                List<PackageInfo> list = pm.getInstalledPackages(0);
                JSONObject map = new JSONObject();
                Map<String, Long> updateTimes = new HashMap<>();
                for (PackageInfo pi : list) {
                    if (pi.packageName != null && pi.versionName != null) {
                        map.put(pi.packageName, pi.versionName);
                        updateTimes.put(pi.packageName, pi.lastUpdateTime);
                    }
                }
                map.put("__now_sec", System.currentTimeMillis() / 1000L);
                postJson(EV_INSTALLED_VERSIONS, map);
                pushInstalledIcons(pm, updateTimes, forceIcons);
            } catch (Exception ignored) {}
        });
    }

    private void pushInstalledIcons(PackageManager pm, Map<String, Long> updateTimes, boolean forceIcons) {
        try {
            String packJson = cachedPackJson;
            if (packJson.isEmpty()) packJson = readFile("pack.json");
            if (packJson.isEmpty()) return;
            JSONObject pack = new JSONObject(packJson);
            JSONArray apps = pack.optJSONArray("apps");
            if (apps == null) return;
            synchronized (pushedIcons) {
                if (forceIcons) pushedIcons.clear();
                pushedIcons.entrySet().removeIf(e -> e.getKey() >= apps.length());
            }
            final int dim = 96;
            for (int i = 0; i < apps.length(); i++) {
                String pkg = apps.getJSONObject(i).optString("package_id", "");
                if (pkg.isEmpty()) {
                    synchronized (pushedIcons) { pushedIcons.remove(i); }
                    continue;
                }
                Long ut = updateTimes.get(pkg);
                if (ut == null) {
                    synchronized (pushedIcons) { pushedIcons.remove(i); }
                    continue;
                }
                String sig = pkg + ":" + ut;
                synchronized (pushedIcons) {
                    if (sig.equals(pushedIcons.get(i))) continue;
                }
                try {
                    Drawable dr = pm.getApplicationIcon(pkg);
                    Bitmap bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888);
                    Canvas cv = new Canvas(bmp);
                    Path clip = new Path();
                    clip.addRoundRect(new RectF(0, 0, dim, dim), 22f, 22f, Path.Direction.CW);
                    cv.clipPath(clip);
                    dr.setBounds(0, 0, dim, dim);
                    dr.draw(cv);
                    int[] px = new int[dim * dim];
                    bmp.getPixels(px, 0, dim, 0, 0, dim, dim);
                    bmp.recycle();

                    byte[] payload = new byte[4 + dim * dim * 4];
                    payload[0] = (byte) (i & 0xFF);
                    payload[1] = (byte) ((i >>> 8) & 0xFF);
                    payload[2] = (byte) ((i >>> 16) & 0xFF);
                    payload[3] = (byte) ((i >>> 24) & 0xFF);
                    int o = 4;
                    for (int argb : px) {
                        payload[o++] = (byte) ((argb >>> 16) & 0xFF);
                        payload[o++] = (byte) ((argb >>> 8) & 0xFF);
                        payload[o++] = (byte) (argb & 0xFF);
                        payload[o++] = (byte) ((argb >>> 24) & 0xFF);
                    }
                    if (view.postEvent(EV_APP_ICON, payload)) {
                        synchronized (pushedIcons) { pushedIcons.put(i, sig); }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private static String cleanDesc(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        if (s.length() > 90) return s.substring(0, 89).trim() + "…";
        return s;
    }

    private void handleFetchRelease(String payload) {
        int idx = -1;
        try {
            JSONObject req = new JSONObject(payload);
            idx = req.getInt("index");
            String urlStr = req.getString("url");

            HttpURLConnection conn = openConnection(urlStr, "GET");
            if (urlStr.contains("api.github.com")) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                if (!cachedGithubToken.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + cachedGithubToken);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = readStream(is);
            conn.disconnect();

            JSONObject resp = new JSONObject();
            resp.put("index", idx);
            if (code >= 200 && code < 300) {
                resp.put("ok", true);
                resp.put("body", body);
            } else {
                resp.put("ok", false);
                resp.put("error", "http " + code);
            }
            postJson(EV_RELEASE_RESULT, resp);
        } catch (Exception e) {
            try {
                JSONObject resp = new JSONObject();
                resp.put("index", idx);
                resp.put("ok", false);
                resp.put("error", e.getMessage() != null ? e.getMessage() : "network error");
                postJson(EV_RELEASE_RESULT, resp);
            } catch (Exception ignored) {}
        }
    }

    private void handleInstallApk(String payload) {
        int idx = -1;
        try {
            JSONObject req = new JSONObject(payload);
            idx = req.getInt("index");
            String urlStr = req.getString("url");
            String name = req.optString("name", "update.apk");

            if (!activity.ensureInstallPermission()) {
                postInstallStatus(idx, "error", "", "", "grant install unknown apps permission");
                return;
            }

            postInstallProgress(idx, 0);
            File apkFile = new File(activity.getCacheDir(), "dl_" + idx + "_" + System.currentTimeMillis() + ".apk");
            final int appIdx = idx;
            downloadToFile(urlStr, apkFile, pct -> postInstallProgress(appIdx, pct));

            String pkgId = "";
            String verName = "";
            PackageInfo archive = activity.getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
            if (archive != null) {
                pkgId = archive.packageName != null ? archive.packageName : "";
                verName = archive.versionName != null ? archive.versionName : "";
            }

            postInstallStatus(idx, "installing", pkgId, verName, "");
            enqueueCommit(new PendingCommit(apkFile, idx, pkgId, verName));
        } catch (Exception e) {
            postInstallStatus(idx, "error", "", "", e.getMessage() != null ? e.getMessage() : "install error");
        }
    }

    private void enqueueCommit(PendingCommit job) {
        PendingCommit toRun = null;
        synchronized (commitQueue) {
            commitQueue.addLast(job);
            if (!commitInFlight) {
                commitInFlight = true;
                toRun = commitQueue.pollFirst();
            }
        }
        if (toRun != null) runCommit(toRun);
    }

    public void onInstallFinished() {
        PendingCommit next = null;
        synchronized (commitQueue) {
            next = commitQueue.pollFirst();
            if (next == null) {
                commitInFlight = false;
            }
        }
        if (next != null) {
            final PendingCommit job = next;
            io.execute(() -> runCommit(job));
        }
    }

    private void runCommit(PendingCommit job) {
        try {
            installApkFile(activity, job.apkFile, job.idx, job.pkgId, job.verName);
        } catch (Exception e) {
            postInstallStatus(job.idx, "error", job.pkgId, job.verName, e.getMessage() != null ? e.getMessage() : "install error");
            onInstallFinished();
        } finally {
            job.apkFile.delete();
        }
    }

    public static void installApkFile(Context ctx, File apkFile, int idx, String pkgId, String verName) throws Exception {
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        if (pkgId != null && !pkgId.isEmpty()) {
            params.setAppPackageName(pkgId);
        }
        int sessionId = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("base.apk", 0, apkFile.length())) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }
            // Stream MUST be closed before commit()!
            Intent cb = new Intent(ctx, InstallReceiver.class);
            cb.putExtra(InstallReceiver.EXTRA_APP_INDEX, idx);
            cb.putExtra(InstallReceiver.EXTRA_PACKAGE_ID, pkgId);
            cb.putExtra(InstallReceiver.EXTRA_VERSION, verName);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, sessionId, cb, flags);
            session.commit(pi.getIntentSender());
        }
    }

    private void handleGistSync(String payload) {
        try {
            JSONObject req = new JSONObject(payload);
            String token = req.getString("token");
            String gistId = req.optString("gist_id", "").trim();
            String localJson = req.getString("local_json");
            long localTs = req.optLong("local_ts", 0L);

            boolean hadLegacyFile = false;
            if (!gistId.isEmpty()) {
                HttpURLConnection get = openConnection("https://api.github.com/gists/" + gistId, "GET");
                get.setRequestProperty("Accept", "application/vnd.github+json");
                get.setRequestProperty("Authorization", "Bearer " + token);
                int code = get.getResponseCode();
                String body = readStream(code >= 200 && code < 300 ? get.getInputStream() : get.getErrorStream());
                get.disconnect();

                if (code >= 200 && code < 300) {
                    JSONObject gist = new JSONObject(body);
                    JSONObject files = gist.optJSONObject("files");
                    if (files != null) {
                        hadLegacyFile = files.has("transfuse-pack.json");
                        String fname = files.has("transfuse.json") ? "transfuse.json" : (hadLegacyFile ? "transfuse-pack.json" : null);
                        if (fname != null) {
                            String remoteContent = files.getJSONObject(fname).optString("content", "");
                            long remoteTs = 0L;
                            try {
                                remoteTs = new JSONObject(remoteContent).optLong("updated_at", 0L);
                            } catch (Exception ignored) {}
                            if (remoteTs > localTs) {
                                JSONObject out = new JSONObject();
                                out.put("ok", true);
                                out.put("gist_id", gistId);
                                out.put("remote_json", remoteContent);
                                out.put("message", "pulled newer pack");
                                postJson(EV_GIST_RESULT, out);
                                return;
                            }
                            if (remoteTs == localTs && remoteTs > 0L && !hadLegacyFile) {
                                JSONObject out = new JSONObject();
                                out.put("ok", true);
                                out.put("gist_id", gistId);
                                out.put("message", "synced");
                                postJson(EV_GIST_RESULT, out);
                                return;
                            }
                        }
                    }
                }
            }

            // Push local pack (POST new gist or PATCH existing)
            String prettyJson = localJson;
            try { prettyJson = new JSONObject(localJson).toString(4); } catch (Exception ignored) {}
            JSONObject fileObj = new JSONObject();
            fileObj.put("content", prettyJson);
            JSONObject filesObj = new JSONObject();
            filesObj.put("transfuse.json", fileObj);
            if (hadLegacyFile) {
                filesObj.put("transfuse-pack.json", JSONObject.NULL);
            }
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("description", "");
            bodyObj.put("public", false);
            bodyObj.put("files", filesObj);

            String endpoint = gistId.isEmpty()
                    ? "https://api.github.com/gists"
                    : "https://api.github.com/gists/" + gistId;
            String method = gistId.isEmpty() ? "POST" : "PATCH";
            HttpURLConnection push = openConnection(endpoint, method);
            push.setRequestProperty("Accept", "application/vnd.github+json");
            push.setRequestProperty("Authorization", "Bearer " + token);
            push.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            push.setDoOutput(true);
            try (OutputStream os = push.getOutputStream()) {
                os.write(bodyObj.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = push.getResponseCode();
            String respBody = readStream(code >= 200 && code < 300 ? push.getInputStream() : push.getErrorStream());
            push.disconnect();

            JSONObject out = new JSONObject();
            if (code >= 200 && code < 300) {
                String newId = new JSONObject(respBody).optString("id", gistId);
                out.put("ok", true);
                out.put("gist_id", newId);
                out.put("message", "pushed pack to gist");
            } else {
                out.put("ok", false);
                out.put("message", "gist http " + code);
            }
            postJson(EV_GIST_RESULT, out);
        } catch (Exception e) {
            try {
                JSONObject out = new JSONObject();
                out.put("ok", false);
                out.put("message", "gist error: " + e.getMessage());
                postJson(EV_GIST_RESULT, out);
            } catch (Exception ignored) {}
        }
    }

    private void handleSearchApps(String payload) {
        try {
            JSONObject req = new JSONObject(payload);
            String q = req.optString("query", "").trim();
            String src = req.optString("source", "all");
            JSONArray out = new JSONArray();
            if (q.length() < 2) {
                view.postEvent(EV_SEARCH_RESULTS, out.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            String enc = URLEncoder.encode(q, "UTF-8");

            if ("all".equals(src) || "gh".equals(src)) {
                try {
                    String ghUrl = "https://api.github.com/search/repositories?q=" + enc + "&sort=stars&per_page=10";
                    HttpURLConnection c = openConnection(ghUrl, "GET");
                    c.setRequestProperty("Accept", "application/vnd.github+json");
                    if (!cachedGithubToken.isEmpty()) {
                        c.setRequestProperty("Authorization", "Bearer " + cachedGithubToken);
                    }
                    if (c.getResponseCode() == 200) {
                        JSONObject root = new JSONObject(readStream(c.getInputStream()));
                        JSONArray items = root.optJSONArray("items");
                        if (items != null) {
                            for (int i = 0; i < items.length(); i++) {
                                JSONObject it = items.getJSONObject(i);
                                JSONObject row = new JSONObject();
                                row.put("name", it.optString("name", ""));
                                row.put("repo", "github:" + it.optString("full_name", ""));
                                row.put("source", "gh");
                                row.put("desc", cleanDesc(it.optString("description", "")));
                                int st = it.optInt("stargazers_count", 0);
                                row.put("stars", st >= 1000 ? String.format("%.1fk", st / 1000.0) : String.valueOf(st));
                                out.put(row);
                            }
                        }
                    }
                    c.disconnect();
                } catch (Exception ignored) {}
            }

            if ("all".equals(src) || "fd".equals(src)) {
                try {
                    String fdUrl = "https://search.f-droid.org/api/search_apps?q=" + enc;
                    HttpURLConnection c = openConnection(fdUrl, "GET");
                    if (c.getResponseCode() == 200) {
                        JSONObject root = new JSONObject(readStream(c.getInputStream()));
                        JSONArray apps = root.optJSONArray("apps");
                        if (apps != null) {
                            int lim = Math.min(apps.length(), 5);
                            for (int i = 0; i < lim; i++) {
                                JSONObject it = apps.getJSONObject(i);
                                String url = it.optString("url", "");
                                String pkg = url.contains("/packages/") ? url.substring(url.lastIndexOf('/') + 1) : "";
                                if (pkg.isEmpty()) continue;
                                JSONObject row = new JSONObject();
                                row.put("name", it.optString("name", pkg));
                                row.put("repo", "fdroid:" + pkg);
                                row.put("source", "fd");
                                row.put("desc", cleanDesc(it.optString("summary", "")));
                                row.put("stars", "f-droid");
                                out.put(row);
                            }
                        }
                    }
                    c.disconnect();
                } catch (Exception ignored) {}
            }

            if ("all".equals(src) || "gl".equals(src)) {
                try {
                    String glUrl = "https://gitlab.com/api/v4/projects?search=" + enc + "&order_by=star_count&per_page=4";
                    HttpURLConnection c = openConnection(glUrl, "GET");
                    if (c.getResponseCode() == 200) {
                        JSONArray items = new JSONArray(readStream(c.getInputStream()));
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject it = items.getJSONObject(i);
                            String path = it.optString("path_with_namespace", "");
                            if (path.isEmpty()) continue;
                            JSONObject row = new JSONObject();
                            row.put("name", it.optString("name", path));
                            row.put("repo", "gitlab:" + path);
                            row.put("source", "gl");
                            row.put("desc", cleanDesc(it.optString("description", "")));
                            row.put("stars", String.valueOf(it.optInt("star_count", 0)));
                            out.put(row);
                        }
                    }
                    c.disconnect();
                } catch (Exception ignored) {}
            }

            view.postEvent(EV_SEARCH_RESULTS, out.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            view.postEvent(EV_SEARCH_RESULTS, "[]".getBytes(StandardCharsets.UTF_8));
        }
    }

    private void handlePreviewRelease(String payload) {
        try {
            JSONObject req = new JSONObject(payload);
            String urlStr = req.getString("url");
            HttpURLConnection conn = openConnection(urlStr, "GET");
            if (urlStr.contains("api.github.com")) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                if (!cachedGithubToken.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + cachedGithubToken);
                }
            }
            int code = conn.getResponseCode();
            String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            conn.disconnect();

            JSONObject resp = new JSONObject();
            if (code >= 200 && code < 300) {
                resp.put("ok", true);
                resp.put("body", body);
            } else {
                resp.put("ok", false);
                resp.put("error", "http " + code);
            }
            postJson(EV_PREVIEW_RESULT, resp);
        } catch (Exception e) {
            try {
                JSONObject resp = new JSONObject();
                resp.put("ok", false);
                resp.put("error", e.getMessage() != null ? e.getMessage() : "network error");
                postJson(EV_PREVIEW_RESULT, resp);
            } catch (Exception ignored) {}
        }
    }

    private void scheduleBackgroundJob(String hoursStr) {
        try {
            long hours = Long.parseLong(hoursStr.trim());
            JobScheduler js = (JobScheduler) activity.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            if (hours <= 0) {
                js.cancel(JOB_ID);
                return;
            }
            ComponentName cn = new ComponentName(activity, UpdateJobService.class);
            JobInfo info = new JobInfo.Builder(JOB_ID, cn)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPeriodic(hours * 3600L * 1000L)
                    .setPersisted(true)
                    .build();
            js.schedule(info);
        } catch (Exception ignored) {}
    }

    public static HttpURLConnection openConnection(String urlStr, String method) throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", "transfuse/0.1");
        return conn;
    }

    public interface ProgressListener {
        void onProgress(int percent);
    }

    public static void downloadToFile(String urlStr, File out) throws Exception {
        downloadToFile(urlStr, out, null);
    }

    public static void downloadToFile(String urlStr, File out, ProgressListener listener) throws Exception {
        String current = urlStr;
        for (int hops = 0; hops < 8; hops++) {
            HttpURLConnection conn = openConnection(current, "GET");
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("empty redirect");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new Exception("download http " + code);
            }
            long total = conn.getContentLengthLong();
            long read = 0;
            int lastPct = -1;
            try (InputStream is = conn.getInputStream();
                 OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = is.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    read += n;
                    if (listener != null && total > 0) {
                        int pct = (int) Math.min(100L, (read * 100L) / total);
                        if (pct >= lastPct + 2 || pct == 100) {
                            lastPct = pct;
                            listener.onProgress(pct);
                        }
                    }
                }
            } finally {
                conn.disconnect();
            }
            return;
        }
        throw new Exception("too many redirects");
    }

    public static String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toString("UTF-8");
    }

    private String readFile(String name) {
        File f = new File(activity.getFilesDir(), name);
        if (!f.exists()) return "";
        try (InputStream is = new FileInputStream(f)) {
            return readStream(is);
        } catch (Exception e) {
            return "";
        }
    }

    private synchronized void writeFile(String name, String content) {
        File tmp = new File(activity.getFilesDir(), name + ".tmp");
        File dst = new File(activity.getFilesDir(), name);
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(content.getBytes(StandardCharsets.UTF_8));
            os.flush();
            tmp.renameTo(dst);
        } catch (Exception ignored) {}
    }

    public void postInstallProgress(int idx, int pct) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("index", idx);
            obj.put("status", "downloading");
            obj.put("progress", pct);
            postJson(EV_INSTALL_STATUS, obj);
        } catch (Exception ignored) {}
    }

    public void postInstallStatus(int idx, String status, String pkg, String ver, String error) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("index", idx);
            obj.put("status", status);
            obj.put("package_id", pkg);
            obj.put("version", ver);
            obj.put("error", error);
            postJson(EV_INSTALL_STATUS, obj);
        } catch (Exception ignored) {}
    }

    public void postImportResult(byte[] raw) {
        view.postEvent(EV_IMPORT_RESULT, raw);
    }

    public void postTheme(boolean dark) {
        view.postEvent(EV_THEME, (dark ? "dark" : "light").getBytes(StandardCharsets.UTF_8));
    }

    public void postTvMode(boolean isTv) {
        view.postEvent(EV_TV_MODE, (isTv ? "tv" : "handheld").getBytes(StandardCharsets.UTF_8));
    }

    public void postDpad(String dir) {
        view.postEvent(EV_DPAD, dir.getBytes(StandardCharsets.UTF_8));
    }

    public void postToast(String msg) {
        view.postEvent(EV_TOAST, msg.getBytes(StandardCharsets.UTF_8));
    }

    private void postJson(int code, JSONObject obj) {
        view.postEvent(code, obj.toString().getBytes(StandardCharsets.UTF_8));
    }
}
