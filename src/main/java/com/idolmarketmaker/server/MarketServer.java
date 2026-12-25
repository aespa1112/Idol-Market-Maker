package com.idolmarketmaker.server;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.Protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 權威市場伺服器（規格 §2、§5、§7.3）：TCP accept、原子搶位、
 * 每連線有界寫出佇列、單發排程自我鏈接回合狀態機、結算失敗復原、
 * 斷線 AI 接管與優雅關閉。純 Java 17、零第三方依賴。
 *
 * <p>設計取捨（任務允許擇一處，於此明示）：</p>
 * <ul>
 *   <li>新聞順序：輿情 shock 在 {@code SimulationEngine.simulate()} 內抽取，
 *       故實際流程為 simulate 回傳後先廣播 PKT_NEWS_EVENT、再廣播
 *       PKT_MARKET_TICK——新聞仍在 tick 之前送達，僅非規格圖示的
 *       「先廣播新聞再模擬」。若 headline 為空或 target 越界則不廣播新聞。</li>
 *   <li>結構性協定錯誤（readFrame 的 ProtocolException，如 payloadLen 過大）
 *       回 ERR_INVALID_PARAM 後關閉該連線；一般參數錯誤（decode 失敗、
 *       非法欄位、方向錯誤封包）回 ERR_INVALID_PARAM 但不關閉，玩家可修正重試。</li>
 *   <li>連線建立即建 session（assignedId=-1）並先送 PKT_LOBBY_STATE，
 *       大廳在 JOIN 前即可顯示即時席次（v7.16 修正：舊版交握等待 JOIN，
 *       連線查看席次永遠收不到狀態）。JOIN 失敗（版本不符、滿席/被佔、
 *       非法參數）只回錯誤碼、保留連線，可換席重試。未加入 session
 *       只收 LOBBY_STATE 與關機通知，遊戲封包（回合／財報／聊天／新聞／
 *       賽季結束）僅廣播已加入者。總 session 上限 64，超額連線直接關閉，
 *       避免未加入連線無界累積執行緒。</li>
 *   <li>reset（主控台指令或賽季結束自動）保留 TCP 連線、清空席次，
 *       session 的 assignedId 失效為 -1；其後 DECISION/CHAT 回
 *       ERR_INVALID_PARAM，直到重新 PKT_JOIN 搶位成功。MODE_SWITCH
 *       此時回 ERR_NOT_HOST（尚未加入者非房主）。</li>
 *   <li>reset 或 shutdown 發生於模擬期間時，以 generation 世代號使該次
 *       結算結果失效：simulate 回傳後直接丟棄，不寫回、不廣播 tick。</li>
 *   <li>限頻為 per-connection sliding window，只計入通過身分驗證的請求；
 *       超標請求丟棄並回 ERR_RATE_LIMITED，不計入窗口。</li>
 * </ul>
 *
 * <p>執行緒皆為 daemon；{@link #shutdown()} 冪等且會停止排程、廣播
 * ERR_SERVER_SHUTDOWN、短暫等寫出佇列排空、關閉所有 socket 與引擎。</p>
 */
public final class MarketServer implements AutoCloseable {

    private static final int WRITE_QUEUE_CAPACITY = 64;
    private static final long SIMULATION_TIMEOUT_SECONDS = 10L;
    private static final int DECISION_RATE_LIMIT = 10; // 次/秒/連線
    private static final int CHAT_RATE_LIMIT = 2;      // 則/秒/連線
    private static final long RATE_WINDOW_MS = 1000L;
    private static final long SHUTDOWN_DRAIN_MS = 200L;

    private final int requestedPort;
    private final int cores;
    private final int decisionWindowMs;
    private final long gameOverDelayMs;

    private final MarketState state = new MarketState();
    private final Set<ClientSession> sessions = ConcurrentHashMap.newKeySet();

    /**
     * 生命週期鎖：序列化 join 搶位+建 session、斷線 leave、reset 與
     * 結算完成寫回，避免席次/session/相位互相競態。模擬計算不在此鎖內。
     * 鎖內只做非阻塞 enqueue，I/O 寫出由各 session writer 執行緒負責。
     */
    private final Object lifecycleLock = new Object();
    private final Object scheduleLock = new Object();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean shutdownDone = new AtomicBoolean(false);
    private final AtomicBoolean failNextSimulation = new AtomicBoolean(false);
    private final AtomicLong generation = new AtomicLong(0L);

    private volatile boolean running = false;
    private volatile ServerSocket serverSocket;
    private volatile SimulationEngine engine;
    private volatile ScheduledExecutorService scheduler;
    private volatile ExecutorService simulationExecutor;
    private volatile ScheduledFuture<?> pendingTask;
    private volatile long roundDeadlineNanos = 0L;
    private volatile int boundPort;

    /**
     * @param port             監聽埠（0 表示由 OS 指派，供測試使用）
     * @param cores            模擬引擎平行度
     * @param decisionWindowMs 每回合決策窗口毫秒數
     * @param gameOverDelayMs  賽季結束展示後自動 reset 的延遲毫秒數
     */
    public MarketServer(int port, int cores, int decisionWindowMs, long gameOverDelayMs) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        if (cores < 1) {
            throw new IllegalArgumentException("cores must be >= 1: " + cores);
        }
        if (decisionWindowMs <= 0) {
            throw new IllegalArgumentException("decisionWindowMs must be > 0: " + decisionWindowMs);
        }
        if (gameOverDelayMs < 0) {
            throw new IllegalArgumentException("gameOverDelayMs must be >= 0: " + gameOverDelayMs);
        }
        this.requestedPort = port;
        this.cores = cores;
        this.decisionWindowMs = decisionWindowMs;
        this.gameOverDelayMs = gameOverDelayMs;
        this.boundPort = port;
    }

    /** 使用規格預設決策窗口（12 秒）與賽季結束延遲（30 秒）。 */
    public MarketServer(int port, int cores) {
        this(port, cores, GameConfig.DECISION_WINDOW_MS, GameConfig.GAME_OVER_DELAY_MS);
    }

    /** v7.17：啟用選配特性化 AI（預設基準 AI，校準不變）。 */
    public void setVariedAi(boolean variedAi) {
        state.setVariedAi(variedAi);
    }

    /** 啟動引擎、排程器與 accept 執行緒。重複啟動或 shutdown 後啟動拋 IllegalStateException。 */
    public void start() throws IOException {
        if (shutdownDone.get()) {
            throw new IllegalStateException("server already shut down");
        }
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("server already started");
        }
        try {
            engine = new SimulationEngine(GameConfig.DEFAULT_NUM_FANS, cores);
            scheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory("market-scheduler"));
            simulationExecutor = Executors.newCachedThreadPool(daemonFactory("market-simulation"));
            ServerSocket socket = new ServerSocket(requestedPort);
            serverSocket = socket;
            boundPort = socket.getLocalPort();
        } catch (IOException | RuntimeException e) {
            // 啟動失敗（如埠被佔用）清理已建資源，允許修正後重試 start()。
            if (scheduler != null) scheduler.shutdownNow();
            if (simulationExecutor != null) simulationExecutor.shutdownNow();
            if (engine != null) engine.close();
            scheduler = null;
            simulationExecutor = null;
            engine = null;
            serverSocket = null;
            started.set(false);
            throw e;
        }
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "market-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /** 實際綁定埠（start 前為建構子指定值）。 */
    public int boundPort() {
        return boundPort;
    }

    /** 供測試檢視權威狀態。 */
    MarketState state() {
        return state;
    }

    /** 測試注入：使下一次 simulate 拋 RuntimeException，用完自動清除。 */
    public void setSimulationFailureForTest(boolean fail) {
        failNextSimulation.set(fail);
    }

    private static java.util.concurrent.ThreadFactory daemonFactory(String prefix) {
        AtomicLong seq = new AtomicLong(0L);
        return runnable -> {
            Thread t = new Thread(runnable, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    private int fanCount() {
        SimulationEngine e = engine;
        return (e != null) ? e.fanCount() : GameConfig.DEFAULT_NUM_FANS;
    }

    // ------------------------------------------------------------------
    // Accept：連線即建未加入 session，先送席次狀態供大廳顯示
    // ------------------------------------------------------------------

    /** 總 session 上限（已加入最多 11，其餘為大廳查看連線）。 */
    private static final int MAX_SESSIONS = 64;

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (running) {
                    System.err.println("[MarketServer] accept failed: " + e.getMessage());
                }
                break;
            }
            if (!running || shutdownDone.get() || sessions.size() >= MAX_SESSIONS) {
                closeQuietly(socket);
                continue;
            }
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(GameConfig.SERVER_SO_TIMEOUT_MS);
                ClientSession session = new ClientSession(
                        socket, socket.getInputStream(), socket.getOutputStream(), -1);
                synchronized (lifecycleLock) {
                    if (!running || shutdownDone.get()) {
                        closeQuietly(socket);
                        continue;
                    }
                    sessions.add(session);
                    session.startWriter();
                    // 大廳先連線查看席次：JOIN 前即送目前席次狀態，
                    // 之後席次變動由 broadcast(lobbyStateFrame) 同步。
                    sendTo(session, lobbyStateFrame());
                }
                session.startReader();
            } catch (IOException e) {
                closeQuietly(socket);
            }
        }
    }

    private static String errorReason(int errorCode) {
        return switch (errorCode) {
            case Protocol.ERR_SEAT_TAKEN -> "seat taken";
            case Protocol.ERR_VERSION_MISMATCH -> "protocol version mismatch";
            case Protocol.ERR_NOT_HOST -> "not host";
            case Protocol.ERR_RATE_LIMITED -> "rate limited";
            case Protocol.ERR_SERVER_SHUTDOWN -> "server shutdown";
            case Protocol.ERR_SIMULATION_FAILED -> "simulation failed";
            default -> "invalid parameter";
        };
    }

    /**
     * JOIN 成功後的共同流程（呼叫端須持有 lifecycleLock，且 session 已註冊、
     * writer 已啟動）：送 JOIN_RESULT、廣播 LOBBY_STATE；若賽季尚在大廳等待，
     * 由首位玩家觸發 beginRound + ROUND_START 廣播 + 排程鎖定；
     * 若已在 DECIDING，單獨補送 ROUND_START（剩餘時間）給新加入者。
     */
    private void onJoinSuccessLocked(ClientSession session, MarketState.JoinOutcome outcome) {
        boolean seasonStarting = state.phase() == MarketState.Phase.LOBBY_WAIT;
        if (seasonStarting) {
            state.beginRound();
            roundDeadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(decisionWindowMs);
            scheduleLockTask();
        }
        sendTo(session, joinResultFrame(outcome));
        broadcast(lobbyStateFrame());
        if (seasonStarting) {
            broadcastJoined(roundStartFrame(state.round(), decisionWindowMs));
        } else if (state.phase() == MarketState.Phase.DECIDING) {
            sendTo(session, roundStartFrame(state.round(), remainMs()));
        }
    }

    private int remainMs() {
        return switch (state.phase()) {
            case DECIDING -> {
                long remain = TimeUnit.NANOSECONDS.toMillis(roundDeadlineNanos - System.nanoTime());
                yield (int) Math.max(0L, Math.min(decisionWindowMs, remain));
            }
            case LOBBY_WAIT -> decisionWindowMs;
            default -> 0; // 結算中 / GAME_OVER
        };
    }

    // ------------------------------------------------------------------
    // 封包組裝
    // ------------------------------------------------------------------

    private byte[] joinResultFrame(MarketState.JoinOutcome outcome) {
        int displayRound = Math.max(1, Math.min(GameConfig.TOTAL_ROUNDS, state.round()));
        Protocol.JoinResult result = new Protocol.JoinResult(
                true, outcome.assignedId(), outcome.isHost(), displayRound, remainMs(),
                state.activeMode(), fanCount(), toFloats(state.cash()), state.priceHistory());
        return Protocol.encodeFrame(Protocol.PKT_JOIN_RESULT, Protocol.encodeJoinResult(result));
    }

    private byte[] spectatorJoinResultFrame() {
        int displayRound = Math.max(1, Math.min(GameConfig.TOTAL_ROUNDS, state.round()));
        Protocol.JoinResult result = new Protocol.JoinResult(
                true, Protocol.SPECTATOR_ID, false, displayRound, remainMs(),
                state.activeMode(), fanCount(), toFloats(state.cash()), state.priceHistory());
        return Protocol.encodeFrame(Protocol.PKT_JOIN_RESULT, Protocol.encodeJoinResult(result));
    }

    private byte[] lobbyStateFrame() {
        Protocol.LobbyState lobby = new Protocol.LobbyState(
                state.hostCompanyId(), state.seatTypes(), state.playerNames());
        return Protocol.encodeFrame(Protocol.PKT_LOBBY_STATE, Protocol.encodeLobbyState(lobby));
    }

    private byte[] roundStartFrame(int round, int windowMs) {
        return Protocol.encodeFrame(Protocol.PKT_ROUND_START,
                Protocol.encodeRoundStart(new Protocol.RoundStart(round, windowMs, state.activeMode())));
    }

    private byte[] errorFrame(int errorCode) {
        return Protocol.encodeFrame(Protocol.PKT_ERROR,
                Protocol.encodeError(new Protocol.ErrorPacket(errorCode, errorReason(errorCode))));
    }

    private byte[] gameOverFrame() {
        Protocol.GameOver over = new Protocol.GameOver(
                state.ranking(), toFloats(state.prices()), toFloats(state.cumRev()));
        return Protocol.encodeFrame(Protocol.PKT_GAME_OVER, Protocol.encodeGameOver(over));
    }

    private static float[] toFloats(double[] values) {
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (float) values[i];
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 廣播與單點送出（慢客戶端斷線 AI 接管）
    // ------------------------------------------------------------------

    /** 對所有 session（含未加入的大廳查看連線）廣播，如 LOBBY_STATE。 */
    private void broadcast(byte[] frame) {
        broadcast(frame, false);
    }

    /** 對已加入玩家與觀戰者（assignedId != -1）廣播遊戲封包；大廳查看者不收。 */
    private void broadcastJoined(byte[] frame) {
        broadcast(frame, true);
    }

    /** 非阻塞 offer；佇列滿（慢客戶端）者於廣播後斷線。 */
    private void broadcast(byte[] frame, boolean joinedOnly) {
        List<ClientSession> failed = null;
        for (ClientSession session : sessions) {
            if (joinedOnly && session.assignedId == -1) {
                continue;
            }
            if (!session.enqueue(frame)) {
                if (failed == null) {
                    failed = new ArrayList<>();
                }
                failed.add(session);
            }
        }
        if (failed != null) {
            for (ClientSession session : failed) {
                closeSession(session);
            }
        }
    }

    private void sendTo(ClientSession session, byte[] frame) {
        if (!session.enqueue(frame)) {
            closeSession(session);
        }
    }

    private void sendError(ClientSession session, int errorCode) {
        sendTo(session, errorFrame(errorCode));
    }

    /**
     * 關閉 session（冪等）：移除註冊、關 socket 喚醒 reader/writer；
     * 若曾成功加入且非關機中，席次轉 AI 託管並廣播 PLAYER_LEFT + LOBBY_STATE。
     */
    private void closeSession(ClientSession session) {
        if (!session.closed.compareAndSet(false, true)) {
            return;
        }
        sessions.remove(session);
        closeQuietly(session.socket);
        session.interruptWriter();
        int leftId = session.assignedId;
        session.assignedId = -1;
        if (leftId >= 0 && !shutdownDone.get()) {
            synchronized (lifecycleLock) {
                // reset 可能已清空席次並使 assignedId 失效；此處 leftId 是關閉前
                // 讀到的值，若 reset 已先行，state.leave 對 AI/空位席次無副作用，
                // 但不應再廣播 PLAYER_LEFT——以席次是否仍為真人判斷。
                if (state.seatTypes()[leftId] == 1) {
                    int newHostId = state.leave(leftId);
                    broadcastJoined(Protocol.encodeFrame(Protocol.PKT_PLAYER_LEFT,
                            Protocol.encodePlayerLeft(new Protocol.PlayerLeft(leftId, newHostId))));
                    broadcast(lobbyStateFrame());
                }
            }
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 關閉失敗無需處理。
        }
    }

    // ------------------------------------------------------------------
    // 回合排程與結算（單發 schedule 自我鏈接）
    // ------------------------------------------------------------------

    private void scheduleLockTask() {
        long gen = generation.get();
        long gameId = state.gameId();
        int round = state.round();
        synchronized (scheduleLock) {
            ScheduledExecutorService exec = scheduler;
            if (exec == null || shutdownDone.get()) {
                return;
            }
            cancelPendingLocked();
            pendingTask = exec.schedule(() -> runLock(gen, gameId, round),
                    decisionWindowMs, TimeUnit.MILLISECONDS);
        }
    }

    private void scheduleResetTask(long gen) {
        synchronized (scheduleLock) {
            ScheduledExecutorService exec = scheduler;
            if (exec == null || shutdownDone.get()) {
                return;
            }
            cancelPendingLocked();
            pendingTask = exec.schedule(() -> {
                if (gen == generation.get() && !shutdownDone.get()) {
                    resetSeason();
                }
            }, gameOverDelayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void cancelPendingLocked() {
        ScheduledFuture<?> task = pendingTask;
        if (task != null) {
            task.cancel(false);
            pendingTask = null;
        }
    }

    private void cancelPendingTask() {
        synchronized (scheduleLock) {
            cancelPendingLocked();
        }
    }

    /**
     * 決策窗口到期：短鎖鎖定快照 → 鎖外模擬（Future 10 秒逾時）→
     * 成功寫回並廣播 NEWS + MARKET_TICK 後推進；失敗/逾時廣播
     * ERR_SIMULATION_FAILED 並以 failRound 跳過該回合（不重試）。
     */
    private void runLock(long gen, long expectedGameId, int expectedRound) {
        MarketState.Snapshot snapshot;
        synchronized (lifecycleLock) {
            if (shutdownDone.get() || gen != generation.get()
                    || state.gameId() != expectedGameId || state.round() != expectedRound
                    || state.phase() != MarketState.Phase.DECIDING) {
                return; // reset/shutdown 已使本次排程失效
            }
            snapshot = state.lockForSimulation();
        }

        SimulationEngine currentEngine = engine;
        ExecutorService executor = simulationExecutor;
        if (currentEngine == null || executor == null) {
            handleSimulationFailure(gen, snapshot);
            return;
        }
        boolean parallel = snapshot.activeMode() == 1;
        long startNanos = System.nanoTime();
        Future<SimulationEngine.Result> future = executor.submit(() -> {
            if (failNextSimulation.getAndSet(false)) {
                throw new RuntimeException("injected simulation failure (test)");
            }
            return currentEngine.simulate(snapshot.gameId(), snapshot.round(),
                    snapshot.decisions(), snapshot.prevHeadShare(),
                    parallel, true, false);
        });
        SimulationEngine.Result result;
        try {
            result = future.get(SIMULATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            handleSimulationFailure(gen, snapshot);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            handleSimulationFailure(gen, snapshot);
            return;
        } catch (Exception e) { // ExecutionException 等
            handleSimulationFailure(gen, snapshot);
            return;
        }
        float computeMs = (System.nanoTime() - startNanos) / 1_000_000.0f;

        if (!isValidResult(result)) {
            handleSimulationFailure(gen, snapshot);
            return;
        }

        synchronized (lifecycleLock) {
            if (shutdownDone.get() || gen != generation.get()) {
                return; // 模擬期間 reset/shutdown，結果丟棄
            }
            state.applyResult(snapshot, result.revenues(), result.heads(), currentEngine.fanCount());
            // 新聞在 tick 之前廣播（取捨見類別註解）。
            if (result.headline() != null && !result.headline().isEmpty()
                    && result.newsTarget() >= 0 && result.newsTarget() < GameConfig.NUM_COMPANIES) {
                try {
                    broadcastJoined(Protocol.encodeFrame(Protocol.PKT_NEWS_EVENT,
                            Protocol.encodeNewsEvent(
                                    new Protocol.NewsEvent(result.newsTarget(), result.headline()))));
                } catch (RuntimeException e) {
                    // headline 超長等 encode 失敗只略過新聞，不得卡死回合推進。
                    System.err.println("[MarketServer] news broadcast skipped: " + e.getMessage());
                }
            }
            Protocol.MarketTick tick = new Protocol.MarketTick(
                    snapshot.round(), snapshot.activeMode(), currentEngine.fanCount(),
                    toFloats(state.cash()), toFloats(state.prices()),
                    toFloats(result.revenues()), computeMs);
            broadcastJoined(Protocol.encodeFrame(Protocol.PKT_MARKET_TICK, Protocol.encodeMarketTick(tick)));

            if (state.advanceAfterBroadcast()) {
                broadcastJoined(gameOverFrame());
                scheduleResetTask(gen);
            } else {
                roundDeadlineNanos = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(decisionWindowMs);
                broadcastJoined(roundStartFrame(state.round(), decisionWindowMs));
                scheduleLockTask();
            }
        }
    }

    private boolean isValidResult(SimulationEngine.Result result) {
        if (result == null || result.revenues() == null || result.heads() == null
                || result.revenues().length != GameConfig.NUM_COMPANIES
                || result.heads().length != GameConfig.NUM_COMPANIES) {
            return false;
        }
        for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
            if (!Double.isFinite(result.revenues()[i]) || !Double.isFinite(result.heads()[i])) {
                return false;
            }
        }
        return true;
    }

    /** 結算失敗復原：廣播錯誤、跳過該回合（現金/股價/cumRev 不動），繼續或結束賽季。 */
    private void handleSimulationFailure(long gen, MarketState.Snapshot snapshot) {
        synchronized (lifecycleLock) {
            if (shutdownDone.get() || gen != generation.get()) {
                return; // reset/shutdown 已接管，不再推進舊賽季
            }
            broadcastJoined(errorFrame(Protocol.ERR_SIMULATION_FAILED));
            if (state.failRound()) {
                broadcastJoined(gameOverFrame());
                scheduleResetTask(gen);
            } else {
                roundDeadlineNanos = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(decisionWindowMs);
                broadcastJoined(roundStartFrame(state.round(), decisionWindowMs));
                scheduleLockTask();
            }
        }
    }

    /**
     * 立即重開新賽季（主控台 reset 與賽季結束自動 reset 共用）：
     * 取消排程、使進行中結算失效、清空席次但保留連線，
     * session 須重新 PKT_JOIN 搶位；廣播 LOBBY_STATE 通知切回大廳。
     */
    public void resetSeason() {
        synchronized (lifecycleLock) {
            generation.incrementAndGet();
            cancelPendingTask();
            state.resetForNewSeason();
            roundDeadlineNanos = 0L;
            for (ClientSession session : sessions) {
                session.assignedId = -1;
            }
            if (!shutdownDone.get()) {
                broadcast(lobbyStateFrame());
            }
        }
    }

    // ------------------------------------------------------------------
    // 優雅關閉
    // ------------------------------------------------------------------

    /**
     * 優雅關閉（冪等，規格 §2.1）：停排程 → 廣播 ERR_SERVER_SHUTDOWN →
     * 等寫出佇列短暫排空 → 關所有 socket/serverSocket → 關引擎與執行緒池。
     */
    public void shutdown() {
        if (!shutdownDone.compareAndSet(false, true)) {
            return;
        }
        running = false;
        generation.incrementAndGet();
        cancelPendingTask();
        ScheduledExecutorService sched = scheduler;
        if (sched != null) {
            sched.shutdownNow();
        }
        if (!sessions.isEmpty()) {
            byte[] frame = errorFrame(Protocol.ERR_SERVER_SHUTDOWN);
            for (ClientSession session : sessions) {
                session.enqueue(frame); // 失敗者隨後一併關閉，不另行廣播離開
            }
            try {
                Thread.sleep(SHUTDOWN_DRAIN_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (ClientSession session : new ArrayList<>(sessions)) {
            closeSession(session);
        }
        ServerSocket socket = serverSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 關閉失敗無需處理。
            }
        }
        ExecutorService simulation = simulationExecutor;
        if (simulation != null) {
            simulation.shutdownNow();
        }
        SimulationEngine currentEngine = engine;
        if (currentEngine != null) {
            currentEngine.close();
        }
    }

    @Override
    public void close() {
        shutdown();
    }

    // ------------------------------------------------------------------
    // ClientSession：每連線 reader/writer 執行緒 + 有界寫出佇列
    // ------------------------------------------------------------------

    private final class ClientSession {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final java.util.concurrent.LinkedBlockingQueue<byte[]> writeQueue =
                new java.util.concurrent.LinkedBlockingQueue<>(WRITE_QUEUE_CAPACITY);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        /** 已搶到的公司席次；-1 表示未加入（大廳查看中，或 reset 後失效）。 */
        private volatile int assignedId;
        private volatile Thread writerThread;

        // 限頻窗口僅由本 session reader 執行緒存取，無需同步。
        private final ArrayDeque<Long> decisionTimestamps = new ArrayDeque<>();
        private final ArrayDeque<Long> chatTimestamps = new ArrayDeque<>();

        private ClientSession(Socket socket, InputStream in, OutputStream out, int assignedId) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.assignedId = assignedId;
        }

        /** 非阻塞入列；佇列滿（64 幀）判定慢客戶端，回傳 false 由呼叫端斷線。 */
        private boolean enqueue(byte[] frame) {
            if (closed.get()) {
                return false;
            }
            return writeQueue.offer(frame);
        }

        private void startWriter() {
            Thread writer = new Thread(this::writerLoop, "market-writer-" + assignedId);
            writer.setDaemon(true);
            writerThread = writer;
            writer.start();
        }

        private void startReader() {
            Thread reader = new Thread(this::readerLoop, "market-reader-" + assignedId);
            reader.setDaemon(true);
            reader.start();
        }

        private void interruptWriter() {
            Thread writer = writerThread;
            if (writer != null) {
                writer.interrupt();
            }
        }

        private void writerLoop() {
            try {
                while (!closed.get()) {
                    byte[] frame = writeQueue.take();
                    out.write(frame);
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // 寫出失敗視為斷線，交由 closeSession 做 AI 接管廣播。
            } finally {
                closeSession(this);
            }
        }

        private void readerLoop() {
            try {
                while (!closed.get() && !shutdownDone.get()) {
                    Protocol.Frame frame;
                    try {
                        frame = Protocol.readFrame(in);
                    } catch (Protocol.ProtocolException e) {
                        // 結構性錯誤（payloadLen 過大等）：回錯誤後關閉連線。
                        sendError(this, Protocol.ERR_INVALID_PARAM);
                        break;
                    }
                    if (frame == null) {
                        break; // EOF：玩家斷線
                    }
                    handlePacket(frame);
                }
            } catch (IOException e) {
                // SoTimeout 逾時或 socket 異常關閉：視為斷線，AI 接管。
            } finally {
                closeSession(this);
            }
        }

        private void handlePacket(Protocol.Frame frame) {
            switch (frame.packetId()) {
                case Protocol.PKT_HEARTBEAT -> sendTo(this,
                        Protocol.encodeFrame(Protocol.PKT_HEARTBEAT, new byte[0]));
                case Protocol.PKT_JOIN -> handleRejoin(frame.payload());
                case Protocol.PKT_DECISION -> handleDecision(frame.payload());
                case Protocol.PKT_CHAT -> handleChat(frame.payload());
                case Protocol.PKT_MODE_SWITCH -> handleModeSwitch(frame.payload());
                case Protocol.PKT_LEAVE -> handleLeave(frame.payload());
                // 未知封包或方向錯誤（server→client 封包）一律參數錯誤，不關閉。
                default -> sendError(this, Protocol.ERR_INVALID_PARAM);
            }
        }

        /** 於同一連線 JOIN 搶位（初始加入與 reset 後重新加入共用）；已加入者重複 JOIN 為參數錯誤，失敗保留連線可換席重試。 */
        private void handleRejoin(byte[] payload) {
            if (assignedId != -1) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            Protocol.Join join;
            try {
                join = Protocol.decodeJoin(payload);
            } catch (IOException e) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            if (join.protoVer() != Protocol.PROTOCOL_VERSION) {
                sendError(this, Protocol.ERR_VERSION_MISMATCH);
                return;
            }
            try {
                Protocol.validatePlayerName(join.playerName());
            } catch (Protocol.ProtocolException e) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            synchronized (lifecycleLock) {
                if (assignedId != -1 || closed.get() || shutdownDone.get()) {
                    if (!closed.get() && !shutdownDone.get()) {
                        sendError(this, Protocol.ERR_INVALID_PARAM);
                    }
                    return;
                }
                if (join.companyId() == Protocol.SPECTATOR_ID) {
                    // 純觀戰：不佔席次、不觸發開局，收遊戲廣播但不能決策。
                    assignedId = Protocol.SPECTATOR_ID;
                    sendTo(this, spectatorJoinResultFrame());
                    broadcast(lobbyStateFrame());
                    if (state.phase() == MarketState.Phase.DECIDING) {
                        sendTo(this, roundStartFrame(state.round(), remainMs()));
                    }
                    return;
                }
                MarketState.JoinOutcome outcome = state.join(join.companyId(), join.playerName());
                if (outcome.errorCode() != 0) {
                    // 保留連線，玩家可換席重試。
                    sendError(this, outcome.errorCode());
                    return;
                }
                assignedId = outcome.assignedId();
                onJoinSuccessLocked(this, outcome);
            }
        }

        /** 主動返回大廳（v7.17）：玩家席次轉 AI 接管、房主移交；觀戰者結束觀戰。連線保留。 */
        private void handleLeave(byte[] payload) {
            try {
                Protocol.decodeLeave(payload);
            } catch (IOException e) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            synchronized (lifecycleLock) {
                int me = assignedId;
                if (me == -1) {
                    sendError(this, Protocol.ERR_INVALID_PARAM);
                    return;
                }
                assignedId = -1;
                if (me >= 0 && state.seatTypes()[me] == 1) {
                    int newHostId = state.leave(me);
                    broadcastJoined(Protocol.encodeFrame(Protocol.PKT_PLAYER_LEFT,
                            Protocol.encodePlayerLeft(new Protocol.PlayerLeft(me, newHostId))));
                }
                broadcast(lobbyStateFrame());
            }
        }

        private void handleDecision(byte[] payload) {
            int me = assignedId;
            if (me < 0) { // 未加入或觀戰者不得決策
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            Protocol.DecisionPacket packet;
            try {
                packet = Protocol.decodeDecision(payload);
            } catch (IOException e) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            if (packet.companyId() != me) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            if (!checkRate(decisionTimestamps, DECISION_RATE_LIMIT)) {
                sendError(this, Protocol.ERR_RATE_LIMITED);
                return;
            }
            MarketState.Ack ack;
            try {
                ack = state.submitDecision(me, new GameConfig.Decision(
                        packet.budget(), packet.quality(), packet.strategyId(), packet.ecoFlag()));
            } catch (IllegalArgumentException | IllegalStateException e) {
                // 參數非法，或 LOBBY_WAIT/GAME_OVER 相位不受理決策。
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            Protocol.DecisionAck reply = new Protocol.DecisionAck(
                    ack.acceptedRound(), ack.queuedForNext(),
                    (float) ack.budget(), (float) ack.quality());
            sendTo(this, Protocol.encodeFrame(Protocol.PKT_DECISION_ACK,
                    Protocol.encodeDecisionAck(reply)));
        }

        private void handleChat(byte[] payload) {
            int me = assignedId;
            if (me < 0) { // 未加入或觀戰者不得發言
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            Protocol.Chat chat;
            try {
                chat = Protocol.decodeChat(payload);
            } catch (IOException e) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            // sender 必須等於自身 assignedId（client 冒用 -1 系統公告亦在此攔截）；
            // message 長度上限（512B）由 decodeChat 驗證。
            if (chat.senderCompanyId() != me || chat.message() == null) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            if (!checkRate(chatTimestamps, CHAT_RATE_LIMIT)) {
                sendError(this, Protocol.ERR_RATE_LIMITED);
                return;
            }
            broadcastJoined(Protocol.encodeFrame(Protocol.PKT_CHAT, Protocol.encodeChat(chat)));
        }

        private void handleModeSwitch(byte[] payload) {
            Protocol.ModeSwitch packet;
            try {
                packet = Protocol.decodeModeSwitch(payload);
            } catch (IOException e) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            int me = assignedId;
            if (me == -1 || !state.isHost(me)) {
                sendError(this, Protocol.ERR_NOT_HOST);
                return;
            }
            if (packet.parallelMode() != 0 && packet.parallelMode() != 1) {
                sendError(this, Protocol.ERR_INVALID_PARAM);
                return;
            }
            state.requestModeSwitch(packet.parallelMode());
        }

        /** Sliding window 限頻：窗口內已達上限回 false（不計入），否則計入並回 true。 */
        private boolean checkRate(ArrayDeque<Long> timestamps, int limit) {
            long now = System.currentTimeMillis();
            while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= RATE_WINDOW_MS) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= limit) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    // ------------------------------------------------------------------
    // 主控台入口
    // ------------------------------------------------------------------

    /**
     * 啟動伺服器並讀取 stdin 指令：{@code shutdown} 優雅關閉、
     * {@code reset} 立即重開新賽季。stdin EOF 僅停止主控台執行緒，
     * 不關閉 server（主執行緒仍等待 shutdown 訊號）。
     * 參數：{@code --port=N}（預設 8888）、{@code --cores=N}
     * （預設 availableProcessors）。
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        int port = GameConfig.DEFAULT_PORT;
        int cores = Runtime.getRuntime().availableProcessors();
        boolean variedAi = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            try {
                if (arg.startsWith("--port=")) {
                    port = Integer.parseInt(arg.substring("--port=".length()));
                } else if (arg.equals("--port") && i + 1 < args.length) {
                    port = Integer.parseInt(args[++i]);
                } else if (arg.startsWith("--cores=")) {
                    cores = Integer.parseInt(arg.substring("--cores=".length()));
                } else if (arg.equals("--cores") && i + 1 < args.length) {
                    cores = Integer.parseInt(args[++i]);
                } else if (arg.equals("--ai=varied")) {
                    variedAi = true;
                } else if (arg.equals("--ai=baseline")) {
                    variedAi = false;
                } else {
                    System.err.println("Unknown argument: " + arg);
                    System.err.println("Usage: MarketServer [--port=8888] [--cores=N] [--ai=baseline|varied]");
                    return;
                }
            } catch (NumberFormatException e) {
                System.err.println("Invalid numeric argument: " + arg);
                return;
            }
        }

        MarketServer server = new MarketServer(port, cores);
        server.setVariedAi(variedAi);
        server.start();
        System.out.println("[MarketServer] listening on port " + server.boundPort()
                + " (cores=" + cores + "). Commands: shutdown, reset");

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.shutdown();
            shutdownLatch.countDown();
        }, "market-shutdown-hook"));

        Thread console = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String command = line.trim().toLowerCase();
                    switch (command) {
                        case "shutdown" -> {
                            server.shutdown();
                            shutdownLatch.countDown();
                            return;
                        }
                        case "reset" -> {
                            server.resetSeason();
                            System.out.println("[MarketServer] season reset; players must re-JOIN.");
                        }
                        case "" -> {
                            // 忽略空行。
                        }
                        default -> System.out.println("Unknown command: " + command
                                + " (commands: shutdown, reset)");
                    }
                }
                // EOF：僅停止主控台執行緒，server 繼續運作。
                System.out.println("[MarketServer] console EOF; server keeps running.");
            } catch (IOException e) {
                System.err.println("[MarketServer] console reader stopped: " + e.getMessage());
            }
        }, "market-console");
        console.setDaemon(true);
        console.start();

        shutdownLatch.await();
    }
}
