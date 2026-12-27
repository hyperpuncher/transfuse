package dev.transfuse.app;

import android.app.Activity;
import android.app.UiModeManager;
import android.view.KeyEvent;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Window;
import org.bloodlang.ui.BloodView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;

public final class MainActivity extends Activity {
    private static final int REQ_EXPORT = 1001;
    private static final int REQ_IMPORT = 1002;
    private static final int BLOOD_VIEW_ID = 0x5452414E;

    static {
        System.loadLibrary("app");
    }

    private BloodView bloodView;
    private HostBridge bridge;
    private String pendingExportJson = "";
    private boolean forceTvMode = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        }

        bloodView = new BloodView(this);
        bloodView.setId(BLOOD_VIEW_ID);

        bridge = new HostBridge(this, bloodView);
        HostBridge.setActive(bridge);
        HostBridge.nativeBind(bridge);

        forceTvMode = getIntent() != null && getIntent().getBooleanExtra("tv", false);
        setContentView(bloodView);
        syncSystemTheme();
    }

    public boolean isNightMode() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    public boolean isTvMode() {
        if (forceTvMode) return true;
        UiModeManager umm = getSystemService(UiModeManager.class);
        if (umm != null && umm.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) {
            return true;
        }
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK)
                == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (bridge != null && isTvMode() && event.getAction() == KeyEvent.ACTION_DOWN) {
            boolean editorFocused = getCurrentFocus() instanceof android.widget.EditText;
            if (!editorFocused) {
                switch (event.getKeyCode()) {
                    case KeyEvent.KEYCODE_DPAD_UP: bridge.postDpad("up"); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: bridge.postDpad("down"); return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT: bridge.postDpad("left"); return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT: bridge.postDpad("right"); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_NUMPAD_ENTER: bridge.postDpad("ok"); return true;
                    case KeyEvent.KEYCODE_MENU: bridge.postDpad("menu"); return true;
                    default: break;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    public void syncSystemTheme() {
        boolean dark = isTvMode() || isNightMode();
        if (bloodView != null) {
            bloodView.setDarkStatusBarIcons(!dark);
        }
        if (bridge != null) {
            bridge.postTheme(dark);
            bridge.postTvMode(isTvMode());
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        syncSystemTheme();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (bridge != null) {
            if (HostBridge.getActive() != bridge) {
                HostBridge.setActive(bridge);
                HostBridge.nativeBind(bridge);
            }
            bridge.refreshInstalledVersions();
        }
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) {
            if (HostBridge.getActive() == bridge) {
                HostBridge.setActive(null);
                HostBridge.nativeBind(null);
            }
            bridge.shutdown();
        }
        super.onDestroy();
    }

    public void launchExportPicker(String json) {
        pendingExportJson = json;
        runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, "transfuse.json");
            startActivityForResult(intent, REQ_EXPORT);
        });
    }

    public void launchImportPicker() {
        runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT);
        });
    }

    public boolean ensureInstallPermission() {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            runOnUiThread(() -> {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            });
            return false;
        }
        return true;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT) {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os != null) {
                    String outJson = pendingExportJson;
                    try { outJson = new JSONObject(pendingExportJson).toString(4); } catch (Exception ignored) {}
                    os.write(outJson.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    bridge.postToast("exported pack json");
                }
            } catch (Exception e) {
                bridge.postToast("export failed: " + e.getMessage());
            }
        } else if (requestCode == REQ_IMPORT) {
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is != null) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                    }
                    bridge.postImportResult(bos.toByteArray());
                }
            } catch (Exception e) {
                bridge.postToast("import failed: " + e.getMessage());
            }
        }
    }
}
