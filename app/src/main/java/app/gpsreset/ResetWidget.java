package app.gpsreset;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/** Виджет на рабочем столе: нажатие = полный сброс GNSS. */
public class ResetWidget extends AppWidgetProvider {

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        updateAll(c);
    }

    static void updateAll(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        int[] ids = m.getAppWidgetIds(new ComponentName(c, ResetWidget.class));
        if (ids == null || ids.length == 0) return;

        boolean run = GnssResetService.running;
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget);

        int bg;
        String status;
        if (run) {
            bg = R.drawable.widget_bg_run;
            status = Status.live;
        } else if (Status.hasLast(c)) {
            bg = Status.lastOk(c) ? R.drawable.widget_bg_ok : R.drawable.widget_bg_fail;
            status = Status.last(c);
        } else {
            bg = R.drawable.widget_bg;
            status = c.getString(R.string.widget_hint);
        }

        v.setInt(R.id.w_root, "setBackgroundResource", bg);
        v.setTextViewText(R.id.w_title,
                c.getString(run ? R.string.widget_title_running : R.string.widget_title));
        v.setTextViewText(R.id.w_status, status);

        Intent i = new Intent(c, ResetActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        PendingIntent pi = PendingIntent.getActivity(c, 0, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        v.setOnClickPendingIntent(R.id.w_root, pi);

        m.updateAppWidget(ids, v);
    }
}
