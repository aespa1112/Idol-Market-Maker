package com.idolmarketmaker.client;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.Protocol;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.SwingUtilities;

/**
 * Client 端 TCP 連線管理（規格 §2.1、§5）。
 *
 * <p>執行緒模型：
 * <ul>
 *   <li><b>Reader 執行緒</b>：阻塞 {@link Protocol#readFrame} 迴圈。
 *       {@code PKT_HEARTBEAT} 直接在此執行緒處理（重置
 *       {@link #lastHeartbeatAt()}），不通知 listener、不經 EDT，
 *       避免 EDT 繪圖忙碌時延遲心跳處理導致誤判逾時（§2.1）。</li>
 *   <li><b>非心跳封包</b>：decode 後統一以
 *       {@link SwingUtilities#invokeLater} 派送至 EDT 再呼叫 listener，
 *       因此 listener 的所有回呼（除無）都在 EDT 上執行，UI 更新免再轉派。</li>
 *   <li><b>Heartbeat 排程器</b>：每 {@link GameConfig#HEARTBEAT_MS} 送出
 *       {@code PKT_HEARTBEAT}，維持大廳／休賽期間連線活性。</li>
 *   <li><b>寫出</b>：所有送出（含心跳）共用同一把鎖，避免多執行緒幀交錯。</li>
 * </ul>
 *
 * <p>斷線通知：非主動 {@link #close()} 的斷線（EOF、SoTimeout、IO 錯誤、
 * 封包解析失敗、寫出失敗）只通知 {@link Listener#onDisconnected} 一次，
 * 且在 EDT 上呼叫。主動 close 不通知。同一實例可重複 connect（斷線後重連），
 * 以 generation 計數隔離舊連線的 reader／排程，避免舊執行緒誤報新連線斷線。</p>
 */
public final class NetworkClient implements AutoCloseable {

    /** 連線事件回呼；所有方法皆在 Swing EDT 上呼叫。 */
    public interface Listener {
        default void onJoinResult(Protocol.JoinResult result) {
        }

        default void onLobbyState(Protocol.LobbyState state) {
        }

        default void onRoundStart(Protocol.RoundStart start) {
        }

        default void onDecisionAck(Protocol.DecisionAck ack) {
        }

        default void onMarketTick(Protocol.MarketTick tick) {
        }

        default void onNewsEvent(Protocol.NewsEvent news) {
        }

        default void onChat(Protocol.Chat chat) {
        }

        default void onPlayerLeft(Protocol.PlayerLeft left) {
        }

        default void onError(Protocol.ErrorPacket error) {
        }

        default void onGameOver(Protocol.GameOver gameOver) {
        }

        /** 非主動斷線時呼叫一次（EDT 上）。主動 {@link #close()} 不觸發。 */
        default void onDisconnected(String reason) {
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 5_000;

    private final Listener listener;
    private final Object writeLock = new Object();
    private final Object stateLock = new Object();

    private Socket socket;
    private OutputStream out;
    private ScheduledExecutorService heartbeatScheduler;
    private Thread readerThread;

    /** 連線世代；每次 connect／close 遞增，舊世代的事件一律忽略。 */
    private volatile int generation;
    private volatile boolean connected;
    private volatile boolean intentionalClose = true;
    private volatile long lastHeartbeatAt;
    private final AtomicBoolean disconnectNotified = new AtomicBoolean(true);

    public NetworkClient(Listener listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    /**
     * 建立 TCP 連線並啟動 reader 執行緒與心跳排程。
     * 若已有連線，先靜默關閉舊連線（不通知 onDisconnected）再連新連線。
     * 本方法會阻塞至連線完成或逾時（5 秒），呼叫端不應在 EDT 上呼叫。
     */
    public void connect(String host, int port) throws IOException {
        Objects.requireNonNull(host, "host");
        Socket newSocket = new Socket();
        try {
            newSocket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            newSocket.setTcpNoDelay(true);
            newSocket.setSoTimeout(GameConfig.CLIENT_SO_TIMEOUT_MS);
        } catch (IOException e) {
            closeQuietly(newSocket);
            throw e;
        }

        final int gen;
        synchronized (stateLock) {
            teardownLocked();
            gen = ++generation;
            socket = newSocket;
            out = newSocket.getOutputStream();
            intentionalClose = false;
            disconnectNotified.set(false);
            connected = true;
            lastHeartbeatAt = System.currentTimeMillis();

            heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "network-heartbeat");
                t.setDaemon(true);
                return t;
            });
            heartbeatScheduler.scheduleAtFixedRate(
                    () -> sendFrame(gen, Protocol.PKT_HEARTBEAT, Protocol.encodeHeartbeat()),
                    GameConfig.HEARTBEAT_MS, GameConfig.HEARTBEAT_MS, TimeUnit.MILLISECONDS);

            InputStream in = new BufferedInputStream(newSocket.getInputStream());
            readerThread = new Thread(() -> readLoop(gen, in), "network-reader");
            readerThread.setDaemon(true);
            readerThread.start();
        }
    }

    /** 送出 PKT_JOIN；companyId = -1 表示隨機分配。未連線時無動作。 */
    public void join(int companyId, String playerName) {
        sendFrame(generation, Protocol.PKT_JOIN,
                Protocol.encodeJoin(new Protocol.Join(
                        Protocol.PROTOCOL_VERSION, companyId, playerName)));
    }

    /** 送出 PKT_DECISION。未連線時無動作。 */
    public void sendDecision(int companyId, float budget, float quality,
                             int strategyId, int ecoFlag) {
        sendFrame(generation, Protocol.PKT_DECISION,
                Protocol.encodeDecision(new Protocol.DecisionPacket(
                        companyId, budget, quality, strategyId, ecoFlag)));
    }

    /** 送出 PKT_CHAT；senderCompanyId 必須等於自身 assignedId。未連線時無動作。 */
    public void sendChat(int senderCompanyId, String message) {
        sendFrame(generation, Protocol.PKT_CHAT,
                Protocol.encodeChat(new Protocol.Chat(senderCompanyId, message)));
    }

    /** 送出 PKT_MODE_SWITCH（僅房主有效）；parallelMode 0 單核／1 多核。未連線時無動作。 */
    public void sendModeSwitch(int parallelMode) {
        sendFrame(generation, Protocol.PKT_MODE_SWITCH,
                Protocol.encodeModeSwitch(new Protocol.ModeSwitch(parallelMode)));
    }

    public boolean isConnected() {
        Socket s = socket;
        return connected && s != null && !s.isClosed();
    }

    /** 最近一次收到伺服器 PKT_HEARTBEAT 的時間（epoch ms）；連線建立時初始化。 */
    public long lastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    /**
     * 主動關閉連線：停心跳排程、關 socket（解除 reader 阻塞）。
     * 冪等，且不觸發 onDisconnected。
     */
    @Override
    public void close() {
        synchronized (stateLock) {
            intentionalClose = true;
            generation++;
            teardownLocked();
        }
    }

    // =====================================================================
    // 內部實作
    // =====================================================================

    /** 須持有 stateLock。關閉目前連線資源（若有），不通知 listener。 */
    private void teardownLocked() {
        connected = false;
        if (heartbeatScheduler != null) {
            heartbeatScheduler.shutdownNow();
            heartbeatScheduler = null;
        }
        closeQuietly(socket);
        socket = null;
        out = null;
        readerThread = null;
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 關閉路徑不向上拋錯
            }
        }
    }

    /**
     * 同步寫出一幀。寫出失敗視為斷線（通知一次）。
     * gen 與目前世代不符（舊連線的殘留排程）時直接忽略。
     */
    private void sendFrame(int gen, int packetId, byte[] payload) {
        OutputStream target;
        synchronized (stateLock) {
            if (gen != generation || !connected || out == null) {
                return;
            }
            target = out;
        }
        synchronized (writeLock) {
            try {
                Protocol.writeFrame(target, packetId, payload);
            } catch (IOException e) {
                handleDisconnect(gen, "寫出失敗：" + describe(e));
            }
        }
    }

    private void readLoop(int gen, InputStream in) {
        String reason = "伺服器已關閉連線";
        try {
            while (true) {
                Protocol.Frame frame = Protocol.readFrame(in);
                if (frame == null) {
                    break; // 幀首 EOF：對端正常關閉
                }
                if (frame.packetId() == Protocol.PKT_HEARTBEAT) {
                    // 規格 §2.1：心跳直接在 reader 執行緒處理，不經 EDT、不通知 listener。
                    lastHeartbeatAt = System.currentTimeMillis();
                    continue;
                }
                dispatch(gen, frame);
            }
        } catch (SocketTimeoutException e) {
            reason = "連線逾時（" + (GameConfig.CLIENT_SO_TIMEOUT_MS / 1000) + " 秒未收到伺服器資料）";
        } catch (IOException e) {
            // 含 ProtocolException（結構錯誤）與中途 EOF：串流完整性已不可信，斷線處理。
            reason = "連線中斷：" + describe(e);
        } catch (RuntimeException e) {
            reason = "封包處理異常：" + describe(e);
        }
        handleDisconnect(gen, reason);
    }

    /** decode 後派送至 EDT 呼叫 listener（心跳已在 readLoop 攔截）。 */
    private void dispatch(int gen, Protocol.Frame frame) throws IOException {
        byte[] payload = frame.payload();
        Runnable callback;
        switch (frame.packetId()) {
            case Protocol.PKT_JOIN_RESULT -> {
                Protocol.JoinResult p = Protocol.decodeJoinResult(payload);
                callback = () -> listener.onJoinResult(p);
            }
            case Protocol.PKT_LOBBY_STATE -> {
                Protocol.LobbyState p = Protocol.decodeLobbyState(payload);
                callback = () -> listener.onLobbyState(p);
            }
            case Protocol.PKT_ROUND_START -> {
                Protocol.RoundStart p = Protocol.decodeRoundStart(payload);
                callback = () -> listener.onRoundStart(p);
            }
            case Protocol.PKT_DECISION_ACK -> {
                Protocol.DecisionAck p = Protocol.decodeDecisionAck(payload);
                callback = () -> listener.onDecisionAck(p);
            }
            case Protocol.PKT_MARKET_TICK -> {
                Protocol.MarketTick p = Protocol.decodeMarketTick(payload);
                callback = () -> listener.onMarketTick(p);
            }
            case Protocol.PKT_NEWS_EVENT -> {
                Protocol.NewsEvent p = Protocol.decodeNewsEvent(payload);
                callback = () -> listener.onNewsEvent(p);
            }
            case Protocol.PKT_CHAT -> {
                Protocol.Chat p = Protocol.decodeChat(payload);
                callback = () -> listener.onChat(p);
            }
            case Protocol.PKT_PLAYER_LEFT -> {
                Protocol.PlayerLeft p = Protocol.decodePlayerLeft(payload);
                callback = () -> listener.onPlayerLeft(p);
            }
            case Protocol.PKT_ERROR -> {
                Protocol.ErrorPacket p = Protocol.decodeError(payload);
                callback = () -> listener.onError(p);
            }
            case Protocol.PKT_GAME_OVER -> {
                Protocol.GameOver p = Protocol.decodeGameOver(payload);
                callback = () -> listener.onGameOver(p);
            }
            default -> {
                // Client 不應收到 JOIN／DECISION／MODE_SWITCH 等 C→S 封包；忽略不中斷連線。
                return;
            }
        }
        SwingUtilities.invokeLater(() -> {
            if (gen != generation) {
                return; // 已重連／關閉，舊連線的遲到封包丟棄
            }
            try {
                callback.run();
            } catch (RuntimeException e) {
                System.err.println("[NetworkClient] listener 回呼異常: " + e);
                e.printStackTrace(System.err);
            }
        });
    }

    /** 非主動斷線的統一入口：清理資源並在 EDT 上通知一次。 */
    private void handleDisconnect(int gen, String reason) {
        synchronized (stateLock) {
            if (gen != generation || intentionalClose) {
                return;
            }
            if (!disconnectNotified.compareAndSet(false, true)) {
                return;
            }
            // 不遞增 generation：斷線前已排入 EDT 的封包（如 ERR_SERVER_SHUTDOWN）
            // 應先於 onDisconnected 送達 listener；重連時 connect() 會遞增世代，
            // 屆時舊封包才會被 dispatch 的世代檢查丟棄。
            teardownLocked();
        }
        SwingUtilities.invokeLater(() -> {
            try {
                listener.onDisconnected(reason);
            } catch (RuntimeException e) {
                System.err.println("[NetworkClient] onDisconnected 回呼異常: " + e);
                e.printStackTrace(System.err);
            }
        });
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg;
    }
}
