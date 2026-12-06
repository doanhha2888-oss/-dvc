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
    public static final String CHANNEL_ALERT_ID = "room_monitor_alert";
    public static final int NOTIFICATION_ID = 1001;
    public static final int ALERT_NOTIFICATION_ID = 1002;
    public static final String ACTION_STOP = "vn.roommonitor.android.STOP";

    private final IBinder binder = new LocalBinder();
    private RoomConnection monitor;
    private volatile Runnable activityListener;
    private volatile String notifTitle = "Doanh Hà";
    private volatile String notifText = "Đang khởi động…";

    private Handler handler;
    private long lastNotifUpdate = 0L;
    private final NumberFormat moneyFmt = NumberFormat.getCurrencyInstance(new Locale("vi", "VN"));

    private String lastTokenA, lastTokenB, lastPlayerId, lastLobbyId, lastRoomAmounts;
    private Set<String> lastRooms;
    private int lastBetAmount;
    private double lastTargetBet, lastMinBalance;
    private boolean userStopped = false;
    private boolean hasNotifiedStop = false;

    public class LocalBinder extends Binder {
        public RoomMonitorService getService() { return RoomMonitorService.this; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannels();
        monitor = new RoomConnection(() -> {
            Runnable listener = activityListener;
            if (listener != null) listener.run();
            updateNotificationThrottled();
            checkAndNotifyStop();
        });

        handler.post(recoveryRunnable);
    }

    // KIỂM TRA VÀ GỬI THÔNG BÁO KHI DỪNG CƯỢC (MỌI TRƯỜNG HỢP)
    private void checkAndNotifyStop() {
        if (monitor != null && !monitor.running && !hasNotifiedStop) {
            String status = monitor.status;
            if (status == null || status.isEmpty()) return;

            // Nếu người dùng chủ động bấm nút Dừng, ta không gửi thông báo làm phiền
            if (userStopped) {
                hasNotifiedStop = true;
                return;
            }

            // Phân loại lý do dừng để thông báo cho phù hợp
            if (status.contains("mục tiêu") || status.contains("Đạt tổng cược")) {
                sendAlertNotification("Đã đạt mục tiêu cược", "Hệ thống đã tự động dừng để bảo toàn lợi nhuận.");
                hasNotifiedStop = true;
            } else if (status.contains("Số dư") || status.contains("ngưỡng") || status.contains("thấp") || status.contains("hết tiền")) {
                sendAlertNotification("Cảnh báo hết tiền!", "Số dư A hoặc B đã xuống dưới ngưỡng. Hãy nạp thêm tiền để hệ thống tự động cược tiếp.");
                hasNotifiedStop = true;
            } else {
                // Các trường hợp lỗi khác (mất kết nối, lỗi API, v.v.)
                sendAlertNotification("Tool đã dừng ngoài ý muốn", "Lý do: " + status);
                hasNotifiedStop = true;
            }
        } else if (monitor != null && monitor.running) {
            // Nếu tool đang chạy lại, reset cờ thông báo
            hasNotifiedStop = false;
        }
    }

    private void sendAlertNotification(String title, String message) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ALERT_ID)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(message)) // Hiển thị đầy đủ nếu dài
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setPriority(NotificationCompat.PRIORITY_HIGH) // Ưu tiên cao (hiện popup)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setDefaults(NotificationCompat.DEFAULT_ALL); // Kêu + Rung

        nm.notify(ALERT_NOTIFICATION_ID, builder.build());
    }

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
                        
                        NotificationManager nm = getSystemService(NotificationManager.class);
                        nm.cancel(ALERT_NOTIFICATION_ID);
                        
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
        this.hasNotifiedStop = false;
        monitor.start(tokenA, tokenB, rooms, playerId, lobbyId, betAmount, targetBet, minBalance, roomAmounts);
        
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.cancel(ALERT_NOTIFICATION_ID);
    }

    public void stopMonitor() {
        this.userStopped = true;
        monitor.stop();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.cancel(ALERT_NOTIFICATION_ID);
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
            
            // Dòng 1: Tổng ván và Tổng cược
            body.append("Ván: ").append(monitor.betRounds);
            if (monitor.cumulativeBet != null) {
                body.append(" · Cược: ").append(moneyFmt.format(monitor.cumulativeBet));
            }

            // Dòng 2: Số dư A và B
            if (monitor.balanceA != null && monitor.balanceB != null) {
                body.append("\nA: ").append(moneyFmt.format(monitor.balanceA));
                body.append(" · B: ").append(moneyFmt.format(monitor.balanceB));
            }
        } else {
            title = "Doanh Hà (Đã dừng)";
            body.append(monitor.status);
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
                .setContentTitle(notifTitle)
                .setContentText(notifText)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(notifText))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", stopPi)
                .build();
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            
            NotificationChannel chBg = new NotificationChannel(CHANNEL_ID, "Doanh Hà (Chạy ngầm)", NotificationManager.IMPORTANCE_LOW);
            chBg.setShowBadge(false);
            nm.createNotificationChannel(chBg);

            NotificationChannel chAlert = new NotificationChannel(CHANNEL_ALERT_ID, "Cảnh báo dừng cược", NotificationManager.IMPORTANCE_HIGH);
            chAlert.setDescription("Thông báo khi bot dừng do hết tiền, đạt mục tiêu hoặc lỗi");
            chAlert.enableVibration(true);
            nm.createNotificationChannel(chAlert);
        }
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
    }
}
