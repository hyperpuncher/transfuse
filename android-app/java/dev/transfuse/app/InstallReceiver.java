package dev.transfuse.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

public final class InstallReceiver extends BroadcastReceiver {
    public static final String EXTRA_APP_INDEX = "app_index";
    public static final String EXTRA_PACKAGE_ID = "package_id";
    public static final String EXTRA_VERSION = "version";

    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        int index = intent.getIntExtra(EXTRA_APP_INDEX, -1);
        String pkg = intent.getStringExtra(EXTRA_PACKAGE_ID);
        String ver = intent.getStringExtra(EXTRA_VERSION);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(confirm);
            }
            return;
        }

        HostBridge bridge = HostBridge.getActive();
        if (bridge == null || index < 0) return;

        if (status == PackageInstaller.STATUS_SUCCESS) {
            bridge.postInstallStatus(index, "installed", pkg != null ? pkg : "", ver != null ? ver : "", "");
        } else {
            String raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            bridge.postInstallStatus(index, "error", pkg != null ? pkg : "", "", friendlyError(status, raw));
        }
        bridge.onInstallFinished();
    }

    private static String friendlyError(int status, String raw) {
        String r = raw != null ? raw : "";
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) return "install cancelled";
        if (r.contains("NO_MATCHING_ABIS")) return "incompatible apk abi";
        if (r.contains("UPDATE_INCOMPATIBLE") || r.contains("INCONSISTENT_CERTIFICATES")) return "signature mismatch";
        if (r.contains("VERSION_DOWNGRADE")) return "version downgrade";
        if (status == PackageInstaller.STATUS_FAILURE_STORAGE) return "insufficient storage";
        if (status == PackageInstaller.STATUS_FAILURE_CONFLICT) return "package conflict";
        if (status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) return "incompatible apk";
        if (r.isEmpty()) return "install failed (" + status + ")";
        String s = r.replace('\r', ' ').replace('\n', ' ').trim();
        return s.length() > 38 ? s.substring(0, 37).trim() + "…" : s;
    }
}
