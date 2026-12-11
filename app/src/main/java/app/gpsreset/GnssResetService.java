package app.gpsreset;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.util.HashSet;
import java.util.Set;

/**
 * Полный сброс GNSS:
 *  1. останавливает свой запрос к приёмнику (чтобы следующий старт был "с нуля");
 *  2. delete_aiding_data без параметров = удалить ВСЁ: эфемериды, альманах, позицию,
 *     время, ионосферу, UTC, здоровье спутников, SV dir/steer, SA, RTI, данные сот;
 *  3. force_time_injection — заново взять точное время по NTP;
 *  4. force_psds_injection — заново скачать прогноз орбит (PSDS, бывш. XTRA);
 *  5. холодный старт: запрос GPS раз в секунду до фикса (макс. 5 мин),
 *     затем ещё 30 с, чтобы чип дочитал эфемериды со спутников.
 *
 * Глубокий режим: если в момент нажатия геолокация выключена, данные стираются
 * при гарантированно остановленном приёмнике (так надёжнее всего на Pixel),
 * после чего служба ждёт включения геолокации до 3 мин и запускает холодный старт.
 */
public class GnssResetService extends Service {

    static final String ACTION_START = "app.gpsreset.START";
    static final String ACTION_STOP = "app.gpsreset.STOP";

    private static final String CHANNEL = "gnss_reset";
    private static final int NOTIF_RUN = 1;
    private static final int NOTIF_RESULT = 2;
    private static final long FIX_TIMEOUT_MS = 5 * 60_000L;
    private static final long AFTER_FIX_MS = 30_000L;
    private static final long WAIT_LOCATION_MS = 3 * 60_000L;

    private static final int END_OK = 0, END_FAIL = 1, END_STOPPED = 2;

    static volatile boolean running;
    private static long lastStartRequest;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private NotificationManager nm;

    private boolean gnssActive;
    private boolean gotFix;
    private long gnssStartedAt;
    private long waitStartedAt;
    private long measuredTtffMs;
    private int chipTtffMs;
    private int satsInView, satsUsed, l5Used;
    private String constellations = "";
    private float bestAcc;

    /** Запуск из видимого экрана (виджет → ResetActivity, кнопка в приложении). */
    static void start(Context c) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastStartRequest < 3000) return; // защита от двойного нажатия
        lastStartRequest = now;
        c.startForegroundService(new Intent(c, GnssResetService.class).setAction(ACTION_START));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        lm = getSystemService(LocationManager.class);
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            finishRun(getString(R.string.res_stopped), END_STOPPED);
            return START_NOT_STICKY;
        }

        try {
            startForeground(NOTIF_RUN, buildNotif(getString(R.string.st_preparing)),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } catch (RuntimeException e) {
            running = false;
            Status.setResult(this, getString(R.string.res_fgs_denied), false);
            stopSelf();
            return START_NOT_STICKY;
        }

        handler.removeCallbacksAndMessages(null);
        boolean wasActive = gnssActive;
        stopGnss();
        resetCounters();
        running = true;
        setLive(getString(R.string.st_preparing));
        // Даём приёмнику остановиться, иначе удаление применится не сразу.
        handler.postDelayed(this::deleteAndInject, wasActive ? 1500 : 400);
        return START_NOT_STICKY;
    }

    private void resetCounters() {
        gotFix = false;
        chipTtffMs = -1;
        measuredTtffMs = 0;
        satsInView = satsUsed = l5Used = 0;
        constellations = "";
        bestAcc = -1f;
    }

    private void deleteAndInject() {
        try {
            String gps = LocationManager.GPS_PROVIDER;
            lm.sendExtraCommand(gps, "delete_aiding_data", null); // null = все типы данных
            lm.sendExtraCommand(gps, "force_time_injection", null);
            lm.sendExtraCommand(gps, "force_psds_injection", null);
        } catch (SecurityException e) {
            finishRun(getString(R.string.res_no_extra_perm), END_FAIL);
            return;
        }
        if (!lm.isLocationEnabled()) {
            // Глубокий сброс: данные стёрты при полностью остановленном приёмнике.
            // Ждём, пока пользователь включит геолокацию, и сразу начинаем холодный старт.
            waitStartedAt = SystemClock.elapsedRealtime();
            setLive(getString(R.string.st_deep_wait_on));
            handler.post(waitForLocationOn);
            return;
        }
        setLive(getString(R.string.st_deleted));
        // Небольшая пауза, чтобы успели прийти время и орбиты из сети.
        handler.postDelayed(this::startGnss, 2500);
    }

    private final Runnable waitForLocationOn = new Runnable() {
        @Override
        public void run() {
            if (lm.isLocationEnabled()) {
                try {
                    lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_time_injection", null);
                    lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_psds_injection", null);
                } catch (SecurityException ignored) {
                }
                setLive(getString(R.string.st_deep_location_on));
                handler.postDelayed(GnssResetService.this::startGnss, 2500);
                return;
            }
            if (SystemClock.elapsedRealtime() - waitStartedAt > WAIT_LOCATION_MS) {
                finishRun(getString(R.string.res_location_off), END_FAIL);
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    private void startGnss() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            finishRun(getString(R.string.res_no_location_perm), END_FAIL);
            return;
        }
        if (!lm.isLocationEnabled()) {
            finishRun(getString(R.string.res_location_off), END_FAIL);
            return;
        }
        try {
            lm.registerGnssStatusCallback(getMainExecutor(), gnssCallback);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f,
                    getMainExecutor(), locationListener);
        } catch (SecurityException | IllegalArgumentException e) {
            finishRun(getString(R.string.res_gnss_error, String.valueOf(e.getMessage())), END_FAIL);
            return;
        }
        gnssActive = true;
        gnssStartedAt = SystemClock.elapsedRealtime();
        handler.postDelayed(timeout, FIX_TIMEOUT_MS);
        handler.post(ticker);
    }

    private void stopGnss() {
        if (!gnssActive) return;
        gnssActive = false;
        try {
            lm.removeUpdates(locationListener);
            lm.unregisterGnssStatusCallback(gnssCallback);
        } catch (RuntimeException ignored) {
        }
    }

    // ---------- обратные вызовы GNSS ----------

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            onFix(loc);
        }

        @Override
        public void onProviderDisabled(String provider) {
            finishRun(getString(R.string.res_location_off), END_FAIL);
        }
    };

    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onFirstFix(int ttffMillis) {
            chipTtffMs = ttffMillis;
        }

        @Override
        public void onSatelliteStatusChanged(GnssStatus st) {
            // В двухчастотном режиме один спутник идёт двумя сигналами (L1 + L5),
            // поэтому считаем уникальные пары "система + номер".
            Set<Integer> seen = new HashSet<>();
            Set<Integer> used = new HashSet<>();
            int[] perConst = new int[8];
            int l5 = 0;
            for (int i = 0; i < st.getSatelliteCount(); i++) {
                int c = st.getConstellationType(i);
                int key = c * 1000 + st.getSvid(i);
                seen.add(key);
                if (!st.usedInFix(i)) continue;
                if (used.add(key) && c > 0 && c < perConst.length) perConst[c]++;
                if (st.hasCarrierFrequencyHz(i) && st.getCarrierFrequencyHz(i) < 1.3e9f) l5++;
            }
            satsInView = seen.size();
            satsUsed = used.size();
            l5Used = l5;
            constellations = formatConstellations(perConst);
        }
    };

    private void onFix(Location loc) {
        if (loc.hasAccuracy() && (bestAcc < 0 || loc.getAccuracy() < bestAcc)) {
            bestAcc = loc.getAccuracy();
        }
        if (gotFix) return;
        gotFix = true;
        measuredTtffMs = SystemClock.elapsedRealtime() - gnssStartedAt;
        handler.removeCallbacks(timeout);
        handler.postDelayed(() -> finishRun(fixSummary(), END_OK), AFTER_FIX_MS);
    }

    private long ttffMs() {
        return chipTtffMs > 0 ? chipTtffMs : measuredTtffMs;
    }

    private String fixSummary() {
        String s = getString(R.string.res_fix, ttffMs() / 1000, bestAcc, satsUsed, l5Used,
                constellations.isEmpty() ? "—" : constellations);
        // Фикс почти мгновенно и чип не сообщил о первом фиксе — значит приёмник
        // не перезапускался: его держит другое приложение.
        if (chipTtffMs <= 0 && measuredTtffMs < 3000) {
            s += " " + getString(R.string.res_warm_warning);
        }
        return s;
    }

    private static String formatConstellations(int[] n) {
        String[] names = {"", "GPS", "SBAS", "ГЛН", "QZSS", "BDS", "GAL", "NavIC"};
        int[] order = {GnssStatus.CONSTELLATION_GPS, GnssStatus.CONSTELLATION_GALILEO,
                GnssStatus.CONSTELLATION_BEIDOU, GnssStatus.CONSTELLATION_GLONASS,
                GnssStatus.CONSTELLATION_QZSS, GnssStatus.CONSTELLATION_IRNSS,
                GnssStatus.CONSTELLATION_SBAS};
        StringBuilder sb = new StringBuilder();
        for (int c : order) {
            if (c <= 0 || c >= n.length || n[c] == 0) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(names[c]).append(' ').append(n[c]);
        }
        return sb.toString();
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!gnssActive) return;
            long sec = (SystemClock.elapsedRealtime() - gnssStartedAt) / 1000;
            if (!gotFix) {
                setLive(getString(R.string.st_searching, sec, satsInView, satsUsed));
            } else {
                setLive(getString(R.string.st_refining, ttffMs() / 1000, bestAcc, satsUsed));
            }
            handler.postDelayed(this, 1000);
        }
    };

    private final Runnable timeout = () ->
            finishRun(getString(R.string.res_timeout, satsInView), END_FAIL);

    // ---------- завершение и уведомления ----------

    private void finishRun(String msg, int end) {
        handler.removeCallbacksAndMessages(null);
        stopGnss();
        running = false;
        Status.setResult(this, msg, end == END_OK);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (end != END_STOPPED) postResult(msg, end == END_OK);
        stopSelf();
    }

    private void setLive(String text) {
        Status.setLive(this, text);
        nm.notify(NOTIF_RUN, buildNotif(text));
    }

    private PendingIntent openAppIntent() {
        return PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotif(String text) {
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, GnssResetService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_gps)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openAppIntent())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_gps),
                        getString(R.string.action_stop), stop).build())
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    private void postResult(String msg, boolean ok) {
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_gps)
                .setContentTitle(getString(ok ? R.string.notif_ok : R.string.notif_fail))
                .setContentText(msg)
                .setStyle(new Notification.BigTextStyle().bigText(msg))
                .setAutoCancel(true)
                .setTimeoutAfter(10 * 60_000L)
                .setContentIntent(openAppIntent())
                .build();
        nm.notify(NOTIF_RESULT, n);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        stopGnss();
        if (running) {
            running = false;
            Status.setLive(this, "");
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
