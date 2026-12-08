package vn.roommonitor.android;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public class RoomConnection {
    static final String BASE_URL    = "https://gs2.qm7.playmidas552.net";
    static final String GAME_ORIGIN = "https://cdn.playmidas552.net";
    static final String WS_URL      = "wss://socket2.qm7.playmidas552.net/ws";
    static final String PLAYER      = "bm-player";
    static final String BANKER      = "bm-banker";
    static final String GAME_CODE   = "baccarat-multi";

    private static final long WS_RECONNECT_MS  = 3000L;
    private static final long BALANCE_POLL_MS  = 3000L;
    private static final long REST_SYNC_MS     = 2000L;
    private static final long HEARTBEAT_MS     = 20000L;
    private static final long MIN_REMAINING_MS = 2000L;

    public volatile boolean running;
    public volatile boolean loadingRooms;
    public volatile String status = "Sẵn sàng";
    public volatile BigDecimal balanceA = null;
    public volatile BigDecimal balanceB = null;
    public final int[] counts = new int[4]; // [player, banker, tie, unknown]
    public final List<String> journal = Collections.synchronizedList(new ArrayList<>());

    public volatile BigDecimal cumulativeBet = BigDecimal.ZERO;
    public volatile BigDecimal pnlA = BigDecimal.ZERO;
    public volatile BigDecimal pnlB = BigDecimal.ZERO;
    public volatile int betRounds = 0;

    // config
    private volatile int betAmount = 100;
    private volatile double targetBet = 0;
    private volatile double minBalance = 0;
    private volatile Map<String, Integer> roomAmounts = Collections.emptyMap();
    private volatile Set<String> rooms = Collections.emptySet();
    private volatile String tokenA = "", tokenB = "";
    private volatile String playerId = "", lobbyId = "";

    // internal
    private final Runnable onChange;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build();
    private volatile WebSocket ws;
    private volatile boolean stopRequested;
    private volatile boolean visible = true;
    private ScheduledExecutorService scheduler;
    private ExecutorService betPool;
    private volatile long lastReconnect = 0;
    private final Set<String> betRoundsPlaced = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<String> betInfoRounds   = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<String> countedHandRounds = Collections.synchronizedSet(new LinkedHashSet<>());
    
    // LƯU LẠI LỰA CHỌN CƯỢC CỦA TỪNG VÁN ĐỂ TÍNH PNL CHÍNH XÁC
    private final Map<String, String[]> roundOptions = Collections.synchronizedMap(new HashMap<>());

    private volatile double balACache = -1, balBCache = -1;
    private final Map<String, String> roundToRoom    = Collections.synchronizedMap(new HashMap<>());
    private final Map<String, String> channelToRoom  = Collections.synchronizedMap(new HashMap<>());
    private final Map<String, JSONObject> pendingEvents = Collections.synchronizedMap(new HashMap<>());

    public RoomConnection(Runnable onChange) { this.onChange = onChange; }

    // ─── static helpers ─────────────────────────────────────────
    public static boolean validToken(String s) {
        return s != null && s.length() >= 8 && s.length() <= 2048;
    }

    private static final Pattern ID_TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    public static Set<String> parseRooms(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) return out;
        for (String line : raw.split("[\\s,;]+")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (ID_TOKEN.matcher(t).matches()
                    && !"rounds".equalsIgnoreCase(t)
                    && !"api".equalsIgnoreCase(t)) {
                out.add(t);
            }
        }
        return out;
    }

    public static String outcomeLabel(int i) {
        switch (i) {
            case 0: return "Con (Player)";
            case 1: return "Cái (Banker)";
            case 2: return "Hòa (Tie)";
            default: return "Khác";
        }
    }

    // ─── lifecycle ──────────────────────────────────────────────
    public void setVisible(boolean v) { visible = v; }
    public void destroy() { stop(); }

    public void start(String tokenA, String tokenB, Set<String> rooms,
                      String playerId, String lobbyId) {
        start(tokenA, tokenB, rooms, playerId, lobbyId,
                betAmount, targetBet, minBalance, "");
    }

    public synchronized void start(String tokenA, String tokenB, Set<String> rooms,
                                   String playerId, String lobbyId,
                                   int betAmount, double targetBet, double minBalance,
                                   String roomAmountsRaw) {
        if (running) return;
        this.tokenA = tokenA == null ? "" : tokenA;
        this.tokenB = tokenB == null ? "" : tokenB;
        this.rooms = new LinkedHashSet<>(rooms);
        this.playerId = playerId == null ? "" : playerId.trim();
        this.lobbyId  = lobbyId  == null ? "" : lobbyId.trim();
        this.betAmount = Math.max(1, betAmount);
        this.targetBet = Math.max(0, targetBet);
        this.minBalance = Math.max(0, minBalance);
        this.roomAmounts = parseRoomAmounts(roomAmountsRaw);
        this.stopRequested = false;
        this.betRoundsPlaced.clear();
        this.betInfoRounds.clear();
        this.countedHandRounds.clear();
        this.roundOptions.clear(); // Reset lựa chọn cược
        this.roundToRoom.clear();
        this.channelToRoom.clear();
        this.pendingEvents.clear();
        this.cumulativeBet = BigDecimal.ZERO;
        this.pnlA = BigDecimal.ZERO;
        this.pnlB = BigDecimal.ZERO;
        this.betRounds = 0;
        Arrays.fill(counts, 0);
        synchronized (journal) { journal.clear(); }
        balACache = -1; balBCache = -1;

        running = true;
        status = "Đang kết nối…";
        betPool = Executors.newFixedThreadPool(Math.max(1, Math.min(8, rooms.size())));
        scheduler = Executors.newScheduledThreadPool(3);
        scheduler.scheduleWithFixedDelay(this::balanceTick,  0,     BALANCE_POLL_MS, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::restSyncTick, 2000,  REST_SYNC_MS,    TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::heartbeatTick, 1000, HEARTBEAT_MS,    TimeUnit.MILLISECONDS);
        connectWs();
        pushUpdate();
    }

    public synchronized void stop() {
        stopRequested = true;
        running = false;
        status = "Đã dừng";
        try { if (ws != null) ws.close(1000, "stop"); } catch (Exception ignored) {}
        ws = null;
        if (scheduler != null) { scheduler.shutdownNow(); scheduler = null; }
        if (betPool != null) { betPool.shutdownNow(); betPool = null; }
        pushUpdate();
    }

    private void pushUpdate() {
        if (onChange != null) main.post(onChange);
    }

    private void journal(String msg) {
        String stamp = new java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                .format(new Date());
        journal.add(stamp + "  " + msg);
        while (journal.size() > 500) journal.remove(0);
        pushUpdate();
    }

    // ─── WebSocket ──────────────────────────────────────────────
    private void connectWs() {
        if (stopRequested) return;
        try {
            Request req = new Request.Builder().url(WS_URL)
                    .header("User-Agent",
                            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 "
                                    + "(KHTML, like Gecko) Chrome/155.0.0.0 Mobile Safari/537.36")
                    .header("Origin", GAME_ORIGIN)
                    .build();
            ws = http.newWebSocket(req, new WsListener());
            status = "Đang mở WS…";
            pushUpdate();
        } catch (Exception e) {
            journal("WS connect lỗi: " + e.getMessage());
            scheduleReconnect();
        }
    }

    private void scheduleReconnect() {
        if (stopRequested || scheduler == null) return;
        long now = System.currentTimeMillis();
        if (now - lastReconnect < WS_RECONNECT_MS) return;
        lastReconnect = now;
        try {
            scheduler.schedule(() -> { if (!stopRequested) connectWs(); },
                    WS_RECONNECT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {}
    }

    private class WsListener extends WebSocketListener {
        @Override public void onOpen(WebSocket webSocket, Response response) {
            status = "WS đã kết nối";
            journal("WS mở, đang gửi subscribe.");
            try {
                if (!playerId.isEmpty()) {
                    JSONObject p = new JSONObject().put("playerId", playerId).put("gameCode", GAME_CODE);
                    webSocket.send("player," + new JSONArray().put("subscribe").put(p).toString());
                }
                if (!lobbyId.isEmpty()) {
                    JSONObject l = new JSONObject().put("lobbyId", lobbyId).put("gameCode", GAME_CODE);
                    webSocket.send("lobby," + new JSONArray().put("subscribe").put(l).toString());
                }
                for (String rid : rooms) {
                    JSONObject r = new JSONObject().put("roomId", rid).put("gameCode", GAME_CODE);
                    webSocket.send("room," + new JSONArray().put("subscribe").put(r).toString());
                }
                journal("Đã gửi subscribe " + rooms.size() + " room.");
            } catch (Exception e) {
                journal("Subscribe lỗi: " + e.getMessage());
            }
            pushUpdate();
        }

        @Override public void onMessage(WebSocket webSocket, String text) {
            try { handleWsMessage(text); } catch (Exception ignored) {}
        }

        @Override public void onFailure(WebSocket webSocket, Throwable t, Response response) {
            journal("WS lỗi: " + (t == null ? "unknown" : t.getMessage()));
            status = "WS mất kết nối";
            pushUpdate();
            scheduleReconnect();
        }

        @Override public void onClosed(WebSocket webSocket, int code, String reason) {
            status = "WS đã đóng";
            pushUpdate();
            scheduleReconnect();
        }
    }

    private void handleWsMessage(String raw) {
        if (raw == null) return;
        String text = raw.trim();
        if (text.isEmpty()) return;
        if (text.startsWith("room,")) text = text.substring(5).trim();
        if (text.equals("pong") || text.equals("ping")
                || text.equals("\"pong\"") || text.equals("\"ping\"")) return;
        int openBracket = text.indexOf('[');
        if (openBracket > 0) text = text.substring(openBracket);
        JSONArray arr;
        try { arr = new JSONArray(text); } catch (Exception e) { return; }
        if (arr.length() < 2) return;
        String event = arr.optString(0, "");
        JSONObject payload = arr.optJSONObject(1);
        if (payload == null) return;
        if (!"roundStartBet".equals(event) && !"roundCloseBet".equals(event)) return;
        JSONObject rnd = payload.optJSONObject("round");
        if (rnd == null) return;
        String roundId = rnd.optString("id", "");
        if (roundId.isEmpty()) return;
        String channelId = payload.optString("channelId", "");
        if (channelId.isEmpty()) channelId = null;

        String roomId = extractRoom(payload);
        if ((roomId == null || roomId.isEmpty())
                && channelId != null && rooms.contains(channelId)) {
            roomId = channelId;
        }
        if (roomId == null || roomId.isEmpty()) roomId = roundToRoom.get(roundId);
        if ((roomId == null || roomId.isEmpty()) && channelId != null)
            roomId = channelToRoom.get(channelId);

        String state = rnd.optString("state", "");
        String closeAt = rnd.optString("closeBetAt", "");
        JSONObject betOptions = rnd.optJSONObject("betOptionsResult");

        if (roomId != null && !roomId.isEmpty()) {
            roundToRoom.put(roundId, roomId);
            if (channelId != null) channelToRoom.put(channelId, roomId);
            if (rooms.contains(roomId)) {
                if ("roundStartBet".equals(event) && "betting".equals(state)) {
                    handleRoundStart(roomId, roundId, closeAt);
                } else if ("roundCloseBet".equals(event)) {
                    recordHandOutcome(roundId, betOptions);
                    handleRoundClose(roomId, roundId, betOptions);
                }
                return;
            }
        }

        try {
            JSONObject pe = new JSONObject();
            pe.put("event", event);
            pe.put("state", state);
            pe.put("closeBetAt", closeAt);
            if (channelId != null) pe.put("channelId", channelId);
            if (betOptions != null) pe.put("betOptionsResult", betOptions);
            pendingEvents.put(roundId, pe);
        } catch (Exception ignored) {}
    }

    private String extractRoom(JSONObject payload) {
        JSONObject room = payload.optJSONObject("room");
        if (room != null) {
            String id = room.optString("id", "");
            if (!id.isEmpty()) return id;
            id = room.optString("roomId", "");
            if (!id.isEmpty()) return id;
        }
        String rid = payload.optString("roomId", "");
        if (!rid.isEmpty()) return rid;
        JSONObject rnd = payload.optJSONObject("round");
        if (rnd != null) {
            rid = rnd.optString("roomId", "");
            if (!rid.isEmpty()) return rid;
            rid = rnd.optString("room_id", "");
            if (!rid.isEmpty()) return rid;
        }
        return null;
    }

    // ─── REST mapping ───────────────────────────────────────────
    private void restSyncTick() {
        if (stopRequested) return;
        if (pendingEvents.isEmpty()) return;
        for (String rid : rooms) {
            if (stopRequested || pendingEvents.isEmpty()) return;
            try {
                HttpUrl url = HttpUrl.parse(BASE_URL + "/table/api/rounds")
                        .newBuilder()
                        .addQueryParameter("room_ids[]", rid)
                        .build();
                Request req = new Request.Builder().url(url)
                        .header("game-identifier", GAME_CODE)
                        .header("origin", GAME_ORIGIN)
                        .header("referer", GAME_ORIGIN + "/")
                        .header("x-client-id", "null")
                        .header("x-authentication-token", tokenA)
                        .header("User-Agent", "Mozilla/5.0")
                        .build();
                try (Response res = http.newCall(req).execute()) {
                    if (res.code() != 200 || res.body() == null) continue;
                    String body = res.body().string();
                    JSONArray data = null;
                    if (body.trim().startsWith("[")) data = new JSONArray(body);
                    else {
                        JSONObject root = new JSONObject(body);
                        for (String k : new String[]{"data", "rounds", "items", "results"}) {
                            JSONArray v = root.optJSONArray(k);
                            if (v != null) { data = v; break; }
                        }
                    }
                    if (data == null) continue;
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject item = data.optJSONObject(i);
                        if (item == null) continue;
                        JSONArray rounds = item.optJSONArray("rounds");
                        if (rounds != null) {
                            for (int j = 0; j < rounds.length(); j++) {
                                JSONObject r = rounds.optJSONObject(j);
                                if (r != null) applyMapping(rid, r);
                            }
                        } else {
                            applyMapping(rid, item);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    private void applyMapping(String roomId, JSONObject rnd) {
        String rid = rnd.optString("id", "");
        if (rid.isEmpty()) return;
        roundToRoom.put(rid, roomId);
        JSONObject pending = pendingEvents.remove(rid);
        if (pending == null) return;
        String channelId = pending.optString("channelId", "");
        if (!channelId.isEmpty()) channelToRoom.put(channelId, roomId);
        String event = pending.optString("event", "");
        String state = pending.optString("state", "");
        String closeAt = pending.optString("closeBetAt", "");
        JSONObject betOptions = pending.optJSONObject("betOptionsResult");
        if ("roundStartBet".equals(event) && "betting".equals(state)) {
            handleRoundStart(roomId, rid, closeAt);
        } else if ("roundCloseBet".equals(event)) {
            recordHandOutcome(rid, betOptions);
            handleRoundClose(roomId, rid, betOptions);
        }
    }

    // ─── Balance ────────────────────────────────────────────────
    private void balanceTick() {
        if (stopRequested) return;
        try {
            double a = fetchBalance(tokenA);
            if (a >= 0) { balACache = a; balanceA = BigDecimal.valueOf(a); }
            double b = fetchBalance(tokenB);
            if (b >= 0) { balBCache = b; balanceB = BigDecimal.valueOf(b); }
            
            // Chỉ kiểm tra số dư khi không có ván nào đang chờ kết quả (tránh dừng nhầm)
            if (betInfoRounds.isEmpty() && minBalance > 0 && balACache >= 0 && balBCache >= 0) {
                if (balACache < minBalance || balBCache < minBalance) {
                    requestStop("Số dư thực sự dưới ngưỡng " + (long) minBalance + "đ.");
                }
            }
            
            pushUpdate();
        } catch (Exception ignored) {}
    }

    private double fetchBalance(String token) {
        if (token == null || token.isEmpty()) return -1;
        String url = BASE_URL
                + "/table/api/plays?q=%7B%22s%22:%5B%22created_at+DESC%22%5D%7D&page=1&per_page=1";
        Request req = new Request.Builder().url(url)
                .header("x-authentication-token", token)
                .header("x-client-id", "null")
                .header("game-identifier", GAME_CODE)
                .header("origin", GAME_ORIGIN)
                .header("referer", GAME_ORIGIN + "/")
                .build();
        try (Response res = http.newCall(req).execute()) {
            if (res.code() != 200 || res.body() == null) return -1;
            JSONObject root = new JSONObject(res.body().string());
            JSONArray plays = root.optJSONArray("plays");
            if (plays == null || plays.length() == 0) return -1;
            JSONObject first = plays.optJSONObject(0);
            if (first == null) return -1;
            JSONObject player = first.optJSONObject("player");
            if (player == null) return -1;
            return player.optDouble("balance", -1);
        } catch (Exception e) { return -1; }
    }

    // ─── Heartbeat ──────────────────────────────────────────────
    private void heartbeatTick() {
        if (stopRequested || ws == null) return;
        try { ws.send("ping"); } catch (Exception ignored) {}
    }

    // ─── Hand stats ─────────────────────────────────────────────
    private void recordHandOutcome(String roundId, JSONObject betOptions) {
        if (!countedHandRounds.add(roundId)) return;
        if (countedHandRounds.size() > 10000) {
            Iterator<String> it = countedHandRounds.iterator();
            for (int i = 0; i < 2000 && it.hasNext(); i++) { it.next(); it.remove(); }
        }
        Double pOut = toPayout(betOptions, PLAYER);
        Double bOut = toPayout(betOptions, BANKER);
        counts[3]++;
        if (pOut != null && bOut != null) {
            if (pOut == 1.0 && bOut == -1.0)                              { counts[3]--; counts[0]++; }
            else if (pOut == -1.0 && (bOut == 1.0 || bOut == 0.95))       { counts[3]--; counts[1]++; }
            else if (pOut == 0.0 && bOut == 0.0)                          { counts[3]--; counts[2]++; }
        }
        pushUpdate();
    }

    // ─── Betting ────────────────────────────────────────────────
    private void handleRoundStart(String roomId, String roundId, String closeAtIso) {
        if (stopRequested) return;
        if (targetReached()) { requestStop("Đạt tổng cược mục tiêu."); return; }
        if (!rooms.contains(roomId)) return;
        if (!betRoundsPlaced.add(roundId)) return;
        long remaining = remainingMs(closeAtIso);
        if (remaining < MIN_REMAINING_MS) {
            journal("⏰ " + tail(roundId) + " chỉ còn " + remaining + "ms, bỏ qua.");
            return;
        }
        final int amount = roomAmounts.getOrDefault(roomId, betAmount);
        if (!hasEnoughBalance(amount)) {
            journal("⚠️ Bỏ qua " + tail(roundId) + " — thiếu số dư.");
            return;
        }
        deductEstimatedBalance(amount);
        
        // TUNG ĐỒNG XU NGẪU NHIÊN CỬA CƯỢC
        boolean aIsPlayer = Math.random() < 0.5;
        final String optionA = aIsPlayer ? PLAYER : BANKER;
        final String optionB = aIsPlayer ? BANKER : PLAYER;

        journal("⚡ Cược " + shortRoom(roomId) + " #" + tail(roundId) 
                + " · A: " + (aIsPlayer ? "PLAYER" : "BANKER") 
                + " · B: " + (aIsPlayer ? "BANKER" : "PLAYER") 
                + " · " + amount + "đ");

        if (betPool == null) return;
        betPool.submit(() -> {
            // Cược thử 1đ
            BetCall pa = placeBet(tokenA, roomId, optionA, 1);
            BetCall pb = placeBet(tokenB, roomId, optionB, 1);
            if (!pa.ok && !pb.ok) {
                refundEstimated(amount);
                journal("❌ Cược fail cả 2: A=" + pa.detail + " B=" + pb.detail);
                return;
            }
            if (!pa.ok || !pb.ok) {
                journal("⚠️ Cược một phần: A=" + pa.ok + " B=" + pb.ok);
                return;
            }
            int remainder = amount - 1;
            if (remainder > 0) {
                BetCall ra = placeBet(tokenA, roomId, optionA, remainder);
                BetCall rb = placeBet(tokenB, roomId, optionB, remainder);
                if (!ra.ok || !rb.ok) {
                    refundEstimated(remainder);
                    journal("❌ Cược phần còn lại fail: A=" + ra.ok + " B=" + rb.ok);
                    return;
                }
            }
            // Lưu lại lựa chọn A và B cho ván này để chút nữa tính PnL
            roundOptions.put(roundId, new String[]{optionA, optionB});
            betInfoRounds.add(roundId);
            journal("🔥 Cược OK " + shortRoom(roomId) + " #" + tail(roundId));
        });
    }

    private void handleRoundClose(String roomId, String roundId, JSONObject result) {
        if (!betInfoRounds.remove(roundId)) return;
        
        // Lấy lại lựa chọn cược của ván này
        String[] opts = roundOptions.remove(roundId);
        String optA = (opts != null) ? opts[0] : PLAYER;
        String optB = (opts != null) ? opts[1] : BANKER;

        int amount = roomAmounts.getOrDefault(roomId, betAmount);
        
        // Tính kết quả cho A và B dựa trên lựa chọn thực tế của họ
        Double outA = toPayout(result, optA);
        Double outB = toPayout(result, optB);

        BigDecimal dA = BigDecimal.ZERO, dB = BigDecimal.ZERO;
        if (outA != null) {
            if (outA == 1.0) dA = BigDecimal.valueOf(amount);
            else if (outA == 0.95) dA = BigDecimal.valueOf(amount * 0.95d);
            else if (outA == -1.0) dA = BigDecimal.valueOf(-amount);
        }
        if (outB != null) {
            if (outB == 1.0) dB = BigDecimal.valueOf(amount);
            else if (outB == 0.95) dB = BigDecimal.valueOf(amount * 0.95d);
            else if (outB == -1.0) dB = BigDecimal.valueOf(-amount);
        }
        
        pnlA = pnlA.add(dA);
        pnlB = pnlB.add(dB);

        boolean tie = (outA != null && outB != null && outA == 0.0 && outB == 0.0);
        boolean settled = (outA != null && outB != null) &&
                (((outA == 1.0 || outA == 0.95) && outB == -1.0) ||
                 ((outB == 1.0 || outB == 0.95) && outA == -1.0));

        if (settled) {
            cumulativeBet = cumulativeBet.add(BigDecimal.valueOf(amount));
            betRounds++;
        } else if (tie) {
            refundEstimated(amount);
        }
        applyWinToEstimated(dA, dB);
        journal("📊 " + tail(roundId) + " · A(" + (optA.equals(PLAYER)?"P":"B") + ") " + signed(dA) 
                + " · B(" + (optB.equals(PLAYER)?"P":"B") + ") " + signed(dB)
                + (tie ? " · HÒA" : ""));
        pushUpdate();
        if (targetBet > 0 && cumulativeBet.doubleValue() >= targetBet) {
            requestStop("Đạt tổng cược mục tiêu.");
        }
    }

    private static final class BetCall {
        final boolean ok; final String detail;
        BetCall(boolean ok, String detail) { this.ok = ok; this.detail = detail; }
    }

    private BetCall placeBet(String token, String roomId, String option, int stake) {
        try {
            JSONObject payload = new JSONObject()
                    .put("roomId", roomId)
                    .put("bets", new JSONArray().put(new JSONObject()
                            .put("betOption", option)
                            .put("stakes", new JSONArray().put(stake))));
            Request req = new Request.Builder()
                    .url(BASE_URL + "/table/api/bets/batch_create")
                    .post(RequestBody.create(payload.toString(),
                            MediaType.parse("application/json;charset=UTF-8")))
                    .header("x-authentication-token", token)
                    .header("x-client-id", "null")
                    .header("game-identifier", GAME_CODE)
                    .header("origin", GAME_ORIGIN)
                    .header("referer", GAME_ORIGIN + "/")
                    .build();
            try (Response res = http.newCall(req).execute()) {
                return new BetCall(res.code() == 200, "HTTP " + res.code());
            }
        } catch (Exception e) {
            return new BetCall(false, e.getClass().getSimpleName());
        }
    }

    // ─── helpers ────────────────────────────────────────────────
    private static Map<String, Integer> parseRoomAmounts(String raw) {
        Map<String, Integer> out = new HashMap<>();
        if (raw == null) return out;
        for (String line : raw.split("\\r?\\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int idx = line.indexOf(':');
            if (idx <= 0) continue;
            try {
                String rid = line.substring(0, idx).trim();
                int amt = Integer.parseInt(line.substring(idx + 1).trim());
                if (!rid.isEmpty() && amt > 0) out.put(rid, amt);
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private boolean targetReached() {
        return targetBet > 0 && cumulativeBet.doubleValue() >= targetBet;
    }

    private void requestStop(String reason) {
        if (stopRequested) return;
        journal("🛑 " + reason);
        stop();
    }

    private boolean hasEnoughBalance(int amount) {
        if (balACache < 0 || balBCache < 0) return true;
        return balACache >= amount && balBCache >= amount;
    }

    private void deductEstimatedBalance(int amt) {
        if (balACache >= 0) { balACache -= amt; balanceA = BigDecimal.valueOf(balACache); }
        if (balBCache >= 0) { balBCache -= amt; balanceB = BigDecimal.valueOf(balBCache); }
        pushUpdate();
    }
    private void refundEstimated(int amt) {
        if (balACache >= 0) { balACache += amt; balanceA = BigDecimal.valueOf(balACache); }
        if (balBCache >= 0) { balBCache += amt; balanceB = BigDecimal.valueOf(balBCache); }
        pushUpdate();
    }
    private void applyWinToEstimated(BigDecimal dA, BigDecimal dB) {
        if (balACache >= 0) { balACache += dA.doubleValue(); balanceA = BigDecimal.valueOf(balACache); }
        if (balBCache >= 0) { balBCache += dB.doubleValue(); balanceB = BigDecimal.valueOf(balBCache); }
    }

    private static Double toPayout(JSONObject r, String key) {
        if (r == null || !r.has(key)) return null;
        try { return Double.parseDouble(r.optString(key, "")); }
        catch (Exception e) { return null; }
    }

    private static long remainingMs(String iso) {
        if (iso == null || iso.isEmpty()) return 999_000;
        try {
            java.time.Instant t = java.time.Instant.parse(
                    iso.replace("Z", "+00:00").replace(" ", "T"));
            return t.toEpochMilli() - System.currentTimeMillis();
        } catch (Exception e) { return 999_000; }
    }

    private static String tail(String id) {
        return id.length() > 6 ? id.substring(id.length() - 6) : id;
    }
    private static String shortRoom(String id) {
        return id.length() > 12 ? id.substring(0, 12) : id;
    }
    private static String signed(BigDecimal v) {
        return (v.signum() >= 0 ? "+" : "") + v.toPlainString();
    }

    // ─── Load rooms ─────────────────────────────────────────────
    public void loadRooms(String token, Consumer<List<String>> onOk, Consumer<String> onErr) {
        if (token == null || token.isEmpty()) { onErr.accept("Token rỗng."); return; }
        loadingRooms = true;
        pushUpdate();
        new Thread(() -> {
            try {
                HttpUrl url = HttpUrl.parse(BASE_URL + "/table/api/rounds");
                Request req = new Request.Builder().url(url)
                        .header("game-identifier", GAME_CODE)
                        .header("origin", GAME_ORIGIN)
                        .header("referer", GAME_ORIGIN + "/")
                        .header("x-client-id", "null")
                        .header("x-authentication-token", token)
                        .header("User-Agent", "Mozilla/5.0")
                        .build();
                try (Response res = http.newCall(req).execute()) {
                    if (res.code() != 200 || res.body() == null) {
                        main.post(() -> onErr.accept("HTTP " + res.code()));
                        return;
                    }
                    String body = res.body().string();
                    Set<String> found = new LinkedHashSet<>();
                    JSONArray data = null;
                    try {
                        if (body.trim().startsWith("[")) data = new JSONArray(body);
                        else data = new JSONObject(body).optJSONArray("rooms");
                    } catch (Exception ignored) {}
                    if (data != null) {
                        for (int i = 0; i < data.length(); i++) {
                            JSONObject it = data.optJSONObject(i);
                            if (it == null) continue;
                            String rid = it.optString("roomId", "");
                            if (rid.isEmpty()) rid = it.optString("room_id", "");
                            if (!rid.isEmpty()) found.add(rid);
                        }
                    }
                    if (found.isEmpty()) {
                        main.post(() -> onErr.accept("Không có room nào."));
                        return;
                    }
                    List<String> list = new ArrayList<>(found);
                    main.post(() -> onOk.accept(list));
                }
            } catch (Exception e) {
                main.post(() -> onErr.accept(e.getMessage()));
            } finally {
                loadingRooms = false;
                pushUpdate();
            }
        }).start();
    }
                            }
