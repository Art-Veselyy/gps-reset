package app.gpsreset;

import android.Manifest;
import android.app.Activity;
import android.app.StatusBarManager;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements Status.Listener {

    private TextView permText, liveText, historyText;
    private Button btnPerm, btnStop;
    private boolean askedOnce;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        View root = findViewById(R.id.root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets s = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(s.left, s.top, s.right, s.bottom);
            return insets;
        });

        permText = findViewById(R.id.perm_text);
        liveText = findViewById(R.id.live_text);
        historyText = findViewById(R.id.history_text);
        btnPerm = findViewById(R.id.btn_perm);
        btnStop = findViewById(R.id.btn_stop);

        btnPerm.setOnClickListener(v -> askPermissions());

        findViewById(R.id.btn_reset).setOnClickListener(v -> {
            if (hasLocation()) {
                GnssResetService.start(this);
            } else {
                askPermissions();
            }
        });

        btnStop.setOnClickListener(v -> startService(
                new Intent(this, GnssResetService.class).setAction(GnssResetService.ACTION_STOP)));

        findViewById(R.id.btn_loc).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)));

        Button btnWidget = findViewById(R.id.btn_widget);
        AppWidgetManager awm = getSystemService(AppWidgetManager.class);
        if (awm != null && awm.isRequestPinAppWidgetSupported()) {
            btnWidget.setOnClickListener(v ->
                    awm.requestPinAppWidget(new ComponentName(this, ResetWidget.class), null, null));
        } else {
            btnWidget.setVisibility(View.GONE);
        }

        Button btnTile = findViewById(R.id.btn_tile);
        if (Build.VERSION.SDK_INT >= 33) {
            btnTile.setOnClickListener(v -> {
                StatusBarManager sbm = getSystemService(StatusBarManager.class);
                sbm.requestAddTileService(new ComponentName(this, ResetTileService.class),
                        getString(R.string.tile_label),
                        Icon.createWithResource(this, R.drawable.ic_gps),
                        getMainExecutor(), result -> { });
            });
        } else {
            btnTile.setVisibility(View.GONE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Status.listener = this;
        refresh();
    }

    @Override
    protected void onPause() {
        if (Status.listener == this) Status.listener = null;
        super.onPause();
    }

    @Override
    public void onStatusChanged() {
        runOnUiThread(this::refresh);
    }

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasNotifications() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermissions() {
        if (askedOnce && !hasLocation()) {
            // Пользователь уже отказал — системный диалог больше не появится, открываем настройки.
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
            return;
        }
        askedOnce = true;
        List<String> p = new ArrayList<>();
        p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        p.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(p.toArray(new String[0]), 1);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        refresh();
    }

    private void refresh() {
        boolean loc = hasLocation();
        boolean notif = hasNotifications();
        if (loc && notif) {
            permText.setText(R.string.perm_ok);
        } else if (!loc) {
            permText.setText(R.string.perm_need_location);
        } else {
            permText.setText(R.string.perm_need_notif);
        }
        btnPerm.setVisibility(loc && notif ? View.GONE : View.VISIBLE);

        boolean run = GnssResetService.running;
        btnStop.setEnabled(run);
        if (run) {
            liveText.setText(Status.live);
        } else if (Status.hasLast(this)) {
            liveText.setText(Status.last(this));
        } else {
            liveText.setText(R.string.no_history);
        }
        String h = Status.history(this);
        historyText.setText(h.isEmpty() ? getString(R.string.no_history) : h);
    }
}
