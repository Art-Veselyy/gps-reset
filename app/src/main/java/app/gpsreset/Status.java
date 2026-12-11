package app.gpsreset;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.service.quicksettings.TileService;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Общее состояние: текущий ход сброса, последний результат, история. */
final class Status {

    interface Listener {
        void onStatusChanged();
    }

    static Listener listener;          // главный экран, если открыт
    static volatile String live = "";   // строка хода текущего сброса

    private static final String PREFS = "gpsreset";
    private static final int HISTORY_SIZE = 15;
    private static boolean tileShowsRunning;

    private Status() {
    }

    static void setLive(Context c, String text) {
        live = text;
        changed(c);
    }

    static void setResult(Context c, String msg, boolean ok) {
        live = "";
        SharedPreferences p = prefs(c);
        String line = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(new Date())
                + "  " + msg;
        String old = p.getString("history", "");
        StringBuilder sb = new StringBuilder(line);
        if (!old.isEmpty()) {
            String[] rows = old.split("\n");
            for (int i = 0; i < rows.length && i < HISTORY_SIZE - 1; i++) {
                sb.append('\n').append(rows[i]);
            }
        }
        p.edit()
                .putString("last", line)
                .putBoolean("last_ok", ok)
                .putString("history", sb.toString())
                .apply();
        changed(c);
    }

    static String last(Context c) {
        return prefs(c).getString("last", "");
    }

    static boolean hasLast(Context c) {
        return prefs(c).contains("last");
    }

    static boolean lastOk(Context c) {
        return prefs(c).getBoolean("last_ok", false);
    }

    static String history(Context c) {
        return prefs(c).getString("history", "");
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void changed(Context c) {
        ResetWidget.updateAll(c);
        boolean run = GnssResetService.running;
        if (run != tileShowsRunning) {
            tileShowsRunning = run;
            try {
                TileService.requestListeningState(c, new ComponentName(c, ResetTileService.class));
            } catch (RuntimeException ignored) {
            }
        }
        if (listener != null) listener.onStatusChanged();
    }
}
