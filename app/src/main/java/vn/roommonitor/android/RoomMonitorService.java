package vn.roommonitor.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.app.NotificationCompat;

import java.text.NumberFormat;
import java.util.Locale;

public class RoomMonitorService extends Service {
    public static final String CHANNEL_ID = "room_monitor_bg";
    public static final int NOTIFICATION_ID = 1001;
    public static final String ACTION_STOP = "vn.roommonitor.android.STOP";

    private final IBinder binder = new LocalBinder();
    private RoomConnection monitor;
    private volatile Runnable activityListener;
    private volatile String notifTitle = "Room Monitor";
    private volatile String notifText = "Đang khởi động…";

    private Handler handler;
    private long lastNotifUpdate = 0L;
    private final NumberFormat moneyFmt = NumberFormat.getCurrencyInstance(new Locale("vi", "VN"));

    public class LocalBinder extends Binder {
        public RoomMonitorService getService() { return RoomMonitorService.this; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannel();
        monitor = new RoomConnection(() -> {
            Runnable listener = activityListener;
            if (listener != null) listener.run();
            updateNotificationThrottled();
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            if (monitor != null) monitor.stop();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification());
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return binder; }

    @Override
    public void onDestroy() {
        if (monitor != null) {
            monitor.destroy();
            monitor = null;
        }
        activityListener = null;
        handler = null;
        super.onDestroy();
    }

    public RoomConnection getMonitor() { return monitor; }
    public void setActivityListener(Runnable listener) { this.activityListener = listener; }
    public void refreshNotification() { updateNotificationThrottled(); }

    // Xử lý giới hạn 6 tiếng của Android 15
    public void onTimeout(int startId, int fgsType) {
        if (monitor != null) monitor.stop();
        stopForegroundCompat();
        stopSelf();
    }

    private void updateNotificationThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastNotifUpdate < 800) return;
        lastNotifUpdate = now;
        if (handler == null || monitor == null) return;

        final String title;
        final StringBuilder body = new StringBuilder();

        if (monitor.running) {
            title = "Đang theo dõi phòng";
            if (monitor.balanceA != null) body.append("A: ").append(moneyFmt.format(monitor.balanceA));
            if (monitor.balanceB != null) {
                if (body.length() > 0) body.append(" · ");
                body.append("B: ").append(moneyFmt.format(monitor.balanceB));
            }
            if (monitor.betRounds > 0) {
                if (body.length() > 0) body.append(" · ");
                body.append(monitor.betRounds).append(" ván");
            }
        } else {
            title = "Sẵn sàng";
            body.append("Nhấn mở app để cấu hình.");
        }
        if (body.length() == 0) body.append("Chưa có dữ liệu");

        notifTitle = title;
        notifText = body.toString();

        handler.post(() -> {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                nm.notify(NOTIFICATION_ID, buildNotification());
            } catch (Exception ignored) {}
        });
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, RoomMonitorService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(notifTitle).setContentText(notifText)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", stopPi)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Theo dõi phòng", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
    }
}