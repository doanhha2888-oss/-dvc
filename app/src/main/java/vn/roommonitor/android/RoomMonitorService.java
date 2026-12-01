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
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.text.NumberFormat;
import java.util.Locale;
import java.util.Set;

public class RoomMonitorService extends Service {
    public static final String CHANNEL_ID = "room_monitor_bg";
    public static final int NOTIFICATION_ID = 1001;
    public static final String ACTION_STOP = "vn.roommonitor.android.STOP";

    private final IBinder binder = new LocalBinder();
    private RoomConnection monitor;
    private volatile Runnable activityListener;
    private volatile String notifTitle = "Doanh Hà";
    private volatile String notifText = "Đang khởi động…";

    private Handler handler;
    private long lastNotifUpdate = 0L;
    private final NumberFormat moneyFmt = NumberFormat.getCurrencyInstance(new Locale("vi", "VN"));

    // Cấu hình lưu trữ để tự phục hồi
    private String lastTokenA, lastTokenB, lastPlayerId, lastLobbyId, lastRoomAmounts;
    private Set<String> lastRooms;
    private int lastBetAmount;
    private double lastTargetBet, lastMinBalance;
    private boolean userStopped = false; 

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

        handler.post(recoveryRunnable);
    }

    // LOGIC TỰ ĐỘNG PHỤC HỒI
    private final Runnable recoveryRunnable = new Runnable() {
        @Override
        public void run() {
            if (monitor != null && !userStopped && !monitor.running) {
                String status = monitor.status;
                
                if (status != null && (status.contains("mục tiêu") || status.contains("Đạt tổng cược"))) {
                    userStopped = true; 
                    return;
                }

                boolean isLowBalanceStop = (status != null && 
                    (status.contains("Số dư") || status.contains("ngưỡng") || status.contains("thấp") || status.contains("hết tiền")));

                if (isLowBalanceStop && monitor.balanceA != null && monitor.balanceB != null) {
                    double balA = monitor.balanceA.doubleValue();
                    double balB = monitor.balanceB.doubleValue();

                    if (balA >= lastMinBalance && balB >= lastMinBalance) {
                        Log.d("RoomMonitorService", "Số dư đã hồi phục, tự động tiếp tục cược!");
                        
                        monitor.start(lastTokenA, lastTokenB, lastRooms, lastPlayerId, lastLobbyId,
                                lastBetAmount, lastTargetBet, lastMinBalance, lastRoomAmounts);
                        
                        if (activityListener != null) {
                            handler.post(() -> {
                                if (monitorServiceListener != null) monitorServiceListener.onAutoRestart();
                            });
                        }
                    }
                }
            }
            handler.postDelayed(this, 5000);
        }
    };

    public interface ServiceListener {
        void onAutoRestart();
    }
    private ServiceListener monitorServiceListener;
    public void setServiceListener(ServiceListener listener) {
        this.monitorServiceListener = listener;
    }

    public void startMonitor(String tokenA, String tokenB, Set<String> rooms, String playerId, String lobbyId,
                             int betAmount, double targetBet, double minBalance, String roomAmounts) {
        this.lastTokenA = tokenA;
        this.lastTokenB = tokenB;
        this.lastRooms = rooms;
        this.lastPlayerId = playerId;
        this.lastLobbyId = lobbyId;
        this.lastBetAmount = betAmount;
        this.lastTargetBet = targetBet;
        this.lastMinBalance = minBalance;
        this.lastRoomAmounts = roomAmounts;
        
        this.userStopped = false; 
        monitor.start(tokenA, tokenB, rooms, playerId, lobbyId, betAmount, targetBet, minBalance, roomAmounts);
    }

    public void stopMonitor() {
        this.userStopped = true;
        monitor.stop();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopMonitor();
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
        if (handler != null) {
            handler.removeCallbacks(recoveryRunnable);
        }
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
            title = "Doanh Hà (Đang chạy)";
            if (monitor.balanceA != null) body.append("A: ").append(moneyFmt.format(monitor.balanceA));
            if (monitor.balanceB != null) {
                if (body.length() > 0) body.append(" · ");
                body.append("B: ").append(moneyFmt.format(monitor.balanceB));
            }
        } else {
            title = "Doanh Hà (Sẵn sàng)";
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
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Doanh Hà", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
    }
}
