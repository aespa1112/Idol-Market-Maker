package com.idolmarketmaker;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.GameConfig.Decision;
import com.idolmarketmaker.client.NetworkClient;
import com.idolmarketmaker.common.Protocol;
import com.idolmarketmaker.server.MarketServer;
import com.idolmarketmaker.server.MarketState;
import com.idolmarketmaker.server.SimulationEngine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 一鍵測試入口（零第三方依賴）：協定、成本裁剪、狀態機、模擬確定性與 Socket 整合。
 * 任一斷言失敗以非零 exit code 結束並印出失敗項。
 */
public final class TestMain {

    private static int passed;
    private static int failed;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        protocolTests();
        configTests();
        stateTests();
        engineTests();
        serverTests();
        spectatorLeaveTests();
        networkClientTests();
        System.out.printf("%nTests: %d passed, %d failed, %d total%n",
                passed, failed, passed + failed);
        if (failed > 0) {
            failures.forEach(f -> System.out.println("FAIL: " + f));
            System.exit(1);
        }
    }

    private static void check(String name, boolean condition) {
        if (condition) {
            passed++;
        } else {
            failed++;
            failures.add(name);
            System.out.println("FAIL: " + name);
        }
    }

    private static void checkClose(String name, double actual, double expected, double eps) {
        check(name + " (actual=" + actual + ", expected=" + expected + ")",
                Math.abs(actual - expected) <= eps);
    }

    // ---------- 協定 ----------

    private static void protocolTests() throws Exception {
        float[] cash = new float[11];
        float[] prices = new float[11];
        float[] revenues = new float[11];
        Arrays.fill(cash, 100f);
        Arrays.fill(prices, 100f);
        Arrays.fill(revenues, 40f);

        Protocol.Join join = Protocol.decodeJoin(
                Protocol.encodeJoin(new Protocol.Join(1, 3, "社長A")));
        check("join round-trip", join.protoVer() == 1 && join.companyId() == 3
                && join.playerName().equals("社長A"));

        float[][] history = {prices.clone(), prices.clone()};
        Protocol.JoinResult jr = Protocol.decodeJoinResult(Protocol.encodeJoinResult(
                new Protocol.JoinResult(true, 3, true, 2, 5000, 1, 1_000_000, cash, history)));
        check("joinResult round-trip", jr.ok() && jr.assignedId() == 3 && jr.isHost()
                && jr.priceHistory().length == 2 && jr.cash()[0] == 100f);

        String[] names = new String[11];
        Arrays.fill(names, "");
        names[3] = "社長A";
        Protocol.LobbyState lobby = Protocol.decodeLobbyState(Protocol.encodeLobbyState(
                new Protocol.LobbyState(3, new byte[11], names)));
        check("lobby round-trip", lobby.hostCompanyId() == 3
                && lobby.playerNames()[3].equals("社長A"));

        check("roundStart payload 12B",
                Protocol.encodeRoundStart(new Protocol.RoundStart(1, 12000, 1)).length == 12);
        Protocol.RoundStart roundStart = Protocol.decodeRoundStart(
                Protocol.encodeRoundStart(new Protocol.RoundStart(4, 12000, 0)));
        check("roundStart round-trip activeMode", roundStart.round() == 4
                && roundStart.windowMs() == 12000 && roundStart.activeMode() == 0);
        check("decision payload 17B", Protocol.encodeDecision(
                new Protocol.DecisionPacket(0, 37f, 1.5f, 0, 0)).length == 17);
        check("decisionAck payload 13B", Protocol.encodeDecisionAck(
                new Protocol.DecisionAck(1, false, 37f, 1.5f)).length == 13);
        check("modeSwitch payload 4B",
                Protocol.encodeModeSwitch(new Protocol.ModeSwitch(1)).length == 4);
        check("marketTick payload 148B", Protocol.encodeMarketTick(new Protocol.MarketTick(
                1, 1, 1_000_000, cash, prices, revenues, 12.5f)).length == 148);
        check("playerLeft payload 8B",
                Protocol.encodePlayerLeft(new Protocol.PlayerLeft(1, 2)).length == 8);
        check("gameOver payload 132B", Protocol.encodeGameOver(new Protocol.GameOver(
                new int[11], prices, revenues)).length == 132);
        check("heartbeat payload 0B", Protocol.encodeHeartbeat().length == 0);
        check("leave payload 0B packet 15", Protocol.encodeLeave().length == 0
                && Protocol.PKT_LEAVE == 15 && Protocol.SPECTATOR_ID == -2);

        Protocol.NewsEvent news = Protocol.decodeNewsEvent(Protocol.encodeNewsEvent(
                new Protocol.NewsEvent(5, "快訊")));
        check("news round-trip", news.targetCompanyId() == 5);
        Protocol.Chat chat = Protocol.decodeChat(
                Protocol.encodeChat(new Protocol.Chat(2, "hello")));
        check("chat round-trip", chat.senderCompanyId() == 2 && chat.message().equals("hello"));
        Protocol.ErrorPacket err = Protocol.decodeError(
                Protocol.encodeError(new Protocol.ErrorPacket(4, "bad")));
        check("error round-trip", err.errorCode() == 4);

        // 幀讀寫
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Protocol.writeFrame(bos, Protocol.PKT_HEARTBEAT, Protocol.encodeHeartbeat());
        Protocol.writeFrame(bos, Protocol.PKT_ROUND_START,
                Protocol.encodeRoundStart(new Protocol.RoundStart(4, 12000, 1)));
        ByteArrayInputStream bis = new ByteArrayInputStream(bos.toByteArray());
        Protocol.Frame f1 = Protocol.readFrame(bis);
        Protocol.Frame f2 = Protocol.readFrame(bis);
        check("frame stream", f1.packetId() == Protocol.PKT_HEARTBEAT
                && f2.packetId() == Protocol.PKT_ROUND_START
                && Protocol.readFrame(bis) == null);

        // 防禦：payloadLen 過大
        ByteArrayOutputStream evil = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(evil);
        dos.writeInt(99_999_999);
        dos.writeShort(Protocol.PKT_JOIN);
        dos.flush();
        check("oversized payloadLen rejected", throwsProtocol(
                () -> Protocol.readFrame(new ByteArrayInputStream(evil.toByteArray()))));

        // 防禦：trailing bytes
        byte[] payload = Protocol.encodeRoundStart(new Protocol.RoundStart(1, 1, 1));
        byte[] trailing = Arrays.copyOf(payload, payload.length + 1);
        check("trailing bytes rejected", throwsProtocol(() -> Protocol.decodeRoundStart(trailing)));

        // 防禦：playerName 控制字元與超長
        check("playerName control char rejected", throwsProtocol(
                () -> Protocol.validatePlayerName("bad\u0001name")));
        check("playerName too long rejected", throwsProtocol(
                () -> Protocol.validatePlayerName("x".repeat(65))));

        // 防禦：historyLen > 13
        float[][] bigHistory = new float[14][11];
        check("historyLen>13 rejected", throwsAny(() -> Protocol.encodeJoinResult(
                new Protocol.JoinResult(true, 0, true, 1, 0, 1, 1_000_000, cash, bigHistory))));
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static boolean throwsProtocol(ThrowingRunnable r) {
        try {
            r.run();
            return false;
        } catch (Protocol.ProtocolException e) {
            return e.errorCode == Protocol.ERR_INVALID_PARAM;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean throwsAny(ThrowingRunnable r) {
        try {
            r.run();
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    // ---------- 成本裁剪 ----------

    private static void configTests() {
        // 特性化 AI 選配：偏好策略正確、基準 AI 不變
        check("varied AI FNC prefers tour", GameConfig.variedAiDecision(7, 1, 100).strategyId() == 2);
        check("varied AI Fantagio prefers digital", GameConfig.variedAiDecision(10, 1, 100).strategyId() == 1);
        check("varied AI CUBE higher quality", GameConfig.variedAiDecision(6, 1, 100).quality() > 1.5);
        check("baseline AI unchanged", GameConfig.aiDecision(7, 1, 100).budget() == 37.0
                && GameConfig.aiDecision(7, 1, 100).quality() == 1.5);
        Decision clamped = GameConfig.clampDecision(0, 50, 60, 1.5, 0, 0);
        checkClose("budget>cash clamps budget", clamped.budget(), 46.25, 1e-9);
        checkClose("budget>cash keeps quality", clamped.quality(), 1.5, 1e-9);

        Decision qClamped = GameConfig.clampDecision(0, 100, 10, 4.0, 0, 0);
        checkClose("quality>3 clamps to 3", qClamped.quality(), 3.0, 1e-9);

        Decision poor = GameConfig.clampDecision(0, 5, 0, 3.0, 2, 0);
        checkClose("quality cost over cash scales quality", poor.quality(),
                5.0 / (2.5 * 1.35), 1e-9);
        checkClose("quality cost over cash zeroes budget", poor.budget(), 0, 1e-9);

        Decision eco = GameConfig.clampDecision(0, 100, 50, 2.0, 0, 1);
        check("eco zeroes budget/quality", eco.budget() == 0 && eco.quality() == 0);
        checkClose("eco cost floor", GameConfig.costFor(0, 100, eco), 8.0, 1e-9);

        Decision tiny = GameConfig.clampDecision(0, 100, 0, 0.5, 1, 0);
        checkClose("normal cost floor 8", GameConfig.costFor(0, 100, tiny), 8.0, 1e-9);

        Decision restructured = GameConfig.clampDecision(0, 4, 37, 1.5, 0, 0);
        check("restructuring zeroes decision",
                restructured.budget() == 0 && restructured.quality() == 0);
        checkClose("restructuring cost", GameConfig.costFor(0, 4, restructured), 2.0, 1e-9);

        Decision ai = GameConfig.aiDecision(3, 2, 100);
        check("ai decision", ai.budget() == 37 && ai.quality() == 1.5
                && ai.strategyId() == (2 + 3) % 4);

        baseRevTests();
    }

    // ---------- 保底全場平均掛鉤（v7.15 方案 B）----------

    private static void baseRevTests() {
        int n = GameConfig.NUM_COMPANIES;
        // 全場基準 AI：平均投入約 41 > 門檻 30，保底全額 8.0
        Decision[] allAi = new Decision[n];
        for (int i = 0; i < n; i++) {
            allAi[i] = GameConfig.aiDecision(i, 1, 100);
        }
        checkClose("baseRev full at baseline field",
                GameConfig.baseRevFor(allAi), 8.0, 1e-9);

        // 全場休團：平均投入 0，保底降至下限 8 × 0.25 = 2.0（休團同領此值）
        Decision[] allEco = new Decision[n];
        Arrays.fill(allEco, new Decision(0, 0, 0, 1));
        checkClose("baseRev floor when field idle",
                GameConfig.baseRevFor(allEco), 2.0, 1e-9);
        checkClose("eco invest is zero",
                GameConfig.investOf(new Decision(0, 0, 2, 1)), 0.0, 1e-9);

        // 全場零投入最低品質：投入 = 0.5×2.5×stratMult ≈ 1.0~1.69，
        // 平均/30 < 0.25，仍在下限 2.0
        Decision[] allZero = new Decision[n];
        for (int i = 0; i < n; i++) {
            allZero[i] = GameConfig.clampDecision(i, 100, 0, 0.5, i % 4, 0);
        }
        checkClose("baseRev floor at zero-invest field",
                GameConfig.baseRevFor(allZero), 2.0, 1e-9);

        // 中間區間：全場投入恰 15（budget 11.25 + 品質費 1.5×2.5×1.0=3.75）
        // → 保底 = 8 × 15/30 = 4.0
        Decision[] mid = new Decision[n];
        Arrays.fill(mid, new Decision(11.25, 1.5, 0, 0));
        checkClose("baseRev proportional in mid range",
                GameConfig.baseRevFor(mid), 4.0, 1e-9);

        // 單席休團、其餘基準 AI：平均仍 > 30，休團席同領全額 8.0
        Decision[] oneEco = allAi.clone();
        oneEco[10] = new Decision(0, 0, 0, 1);
        checkClose("baseRev full with single eco seat",
                GameConfig.baseRevFor(oneEco), 8.0, 1e-9);

        // 名目投入不乘 costRate：CUBE（costRate 0.35）與他社同決策投入相同
        checkClose("invest nominal ignores costRate",
                GameConfig.investOf(new Decision(10, 1.5, 0, 0)), 13.75, 1e-9);
    }

    // ---------- 狀態機 ----------

    private static void stateTests() {
        MarketState state = new MarketState();
        check("initial lobby", state.phase() == MarketState.Phase.LOBBY_WAIT
                && state.hostCompanyId() == -1 && state.round() == 1);

        MarketState.JoinOutcome host = state.join(3, "host");
        check("first join becomes host", host.assignedId() == 3 && host.isHost());
        MarketState.JoinOutcome taken = state.join(3, "other");
        check("seat taken", taken.errorCode() == Protocol.ERR_SEAT_TAKEN);
        check("invalid company", state.join(99, "x").errorCode()
                == Protocol.ERR_INVALID_PARAM);
        MarketState.JoinOutcome second = state.join(5, "second");
        check("second join not host", second.assignedId() == 5 && !second.isHost());

        state.beginRound();
        check("deciding phase", state.phase() == MarketState.Phase.DECIDING);
        MarketState.Ack ack = state.submitDecision(3, new Decision(37, 1.5, 0, 0));
        check("deciding ack", !ack.queuedForNext() && ack.acceptedRound() == 1);
        check("invalid strategy rejected", throwsAny(
                () -> state.submitDecision(3, new Decision(1, 1, 9, 0))));
        check("NaN rejected", throwsAny(
                () -> state.submitDecision(3, new Decision(Double.NaN, 1, 0, 0))));

        MarketState.Snapshot snap = state.lockForSimulation();
        check("simulating phase", state.phase() == MarketState.Phase.SIMULATING);
        check("snapshot fills AI decisions", snap.decisions()[0] != null
                && snap.decisions()[3].budget() == 37);

        MarketState.Ack queued = state.submitDecision(3, new Decision(20, 1.0, 1, 0));
        check("locked decision queued", queued.queuedForNext()
                && queued.acceptedRound() == 2);

        double[] revenues = new double[11];
        double[] heads = new double[11];
        Arrays.fill(revenues, 40);
        Arrays.fill(heads, 1_000_000.0 / 11);
        state.applyResult(snap, revenues, heads, 1_000_000);
        check("broadcast phase", state.phase() == MarketState.Phase.BROADCAST);
        check("cash updated", state.cash()[3] > 0 && state.cumRev()[3] == 40);
        check("price history grows", state.priceHistory().length == 2);

        boolean over = state.advanceAfterBroadcast();
        check("advance to round 2", !over && state.round() == 2
                && state.phase() == MarketState.Phase.DECIDING);
        MarketState.Snapshot snap2 = state.lockForSimulation();
        check("nextRoundBuffer merged", snap2.decisions()[3].budget() == 20);

        double cashBefore = state.cash()[3];
        boolean failOver = state.failRound();
        check("failRound skips round", !failOver && state.round() == 3
                && state.phase() == MarketState.Phase.DECIDING
                && state.cash()[3] == cashBefore);

        int newHost = state.leave(3);
        check("host transfer", newHost == 5 && state.hostCompanyId() == 5
                && state.seatTypes()[3] == 2);
        int noHost = state.leave(5);
        check("host empty after all leave", noHost == -1 && state.hostCompanyId() == -1);

        // Round 12 失敗直跳 GAME_OVER
        MarketState late = new MarketState();
        late.join(0, "a");
        for (int r = 1; r <= 11; r++) {
            late.beginRound();
            MarketState.Snapshot s = late.lockForSimulation();
            double[] rev = new double[11];
            double[] hd = new double[11];
            Arrays.fill(rev, 40);
            Arrays.fill(hd, 1_000_000.0 / 11);
            late.applyResult(s, rev, hd, 1_000_000);
            late.advanceAfterBroadcast();
        }
        check("reached round 12", late.round() == 12);
        late.lockForSimulation();
        boolean lateOver = late.failRound();
        check("round12 failure goes game over", lateOver
                && late.phase() == MarketState.Phase.GAME_OVER && late.round() == 13);
        check("game over decision rejected", throwsAny(
                () -> late.submitDecision(0, new Decision(37, 1.5, 0, 0))));

        late.resetForNewSeason();
        check("reset new season", late.gameId() == 2 && late.round() == 1
                && late.hostCompanyId() == -1
                && late.phase() == MarketState.Phase.LOBBY_WAIT
                && late.seatTypes()[0] == 0 && late.cash()[0] == 100);
        check("lobby wait decision rejected", throwsAny(
                () -> late.submitDecision(0, new Decision(37, 1.5, 0, 0))));
    }

    // ---------- 模擬確定性 ----------

    private static void engineTests() {
        Decision[] decisions = new Decision[11];
        double[] prevShare = new double[11];
        for (int i = 0; i < 11; i++) {
            decisions[i] = GameConfig.aiDecision(i, 1, 100);
            prevShare[i] = 1.0 / 11;
        }
        try (SimulationEngine engine = new SimulationEngine(100_000, 4)) {
            SimulationEngine.Result single = engine.simulateSingleThread(
                    1, 1, decisions, prevShare, true, false);
            SimulationEngine.Result parallel = engine.simulateParallel(
                    1, 1, decisions, prevShare, true, false);
            check("bit-exact revenues", Arrays.equals(single.revenues(), parallel.revenues()));
            check("bit-exact heads", Arrays.equals(single.heads(), parallel.heads()));
            check("exit rate sane", single.exitRate() > 0 && single.exitRate() < 0.5);
            double totalRev = Arrays.stream(single.revenues()).sum();
            // 消費額正規化至 1M 經濟校準：保底 88M + 分配消費約 359M
            check("industry revenue sane", totalRev > 380 && totalRev < 520);

            SimulationEngine.Result again = engine.simulateParallel(
                    1, 1, decisions, prevShare, true, false);
            check("deterministic repeat", Arrays.equals(parallel.revenues(), again.revenues()));

            SimulationEngine.Result noEvents = engine.simulateParallel(
                    1, 1, decisions, prevShare, false, true);
            check("events disabled zero shock",
                    Arrays.stream(noEvents.newsShock()).allMatch(v -> v == 0));

            // 頭條庫擴充不得改變數值：golden 值為擴充前（v7.16）同 seed 實測。
            Decision[] goldenDecisions = new Decision[11];
            for (int i = 0; i < 11; i++) {
                goldenDecisions[i] = GameConfig.aiDecision(i, 3, 100);
            }
            SimulationEngine.Result golden = engine.simulate(
                    42, 3, goldenDecisions, prevShare, false, true, false);
            checkClose("headline expansion numeric golden rev0",
                    golden.revenues()[0], 54.106200335025, 1e-9);
            checkClose("headline expansion numeric golden exit",
                    golden.exitRate(), 0.065968984179, 1e-12);
            java.util.Set<String> headlines = new java.util.HashSet<>();
            for (long g = 1; g <= 40; g++) {
                headlines.add(engine.simulate(g, 2, goldenDecisions, prevShare,
                        false, true, false).headline());
            }
            check("headline library variety (" + headlines.size() + " distinct)",
                    headlines.size() >= 8);
        }
    }

    // ---------- Socket 整合 ----------

    private static final class RawClient implements AutoCloseable {
        final Socket socket;
        final BlockingQueue<Protocol.Frame> frames = new LinkedBlockingQueue<>();
        volatile boolean closed;

        RawClient(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(10_000);
            Thread reader = new Thread(() -> {
                try {
                    Protocol.Frame frame;
                    while ((frame = Protocol.readFrame(socket.getInputStream())) != null) {
                        frames.add(frame);
                    }
                } catch (IOException ignored) {
                    // 關閉時結束
                } finally {
                    closed = true;
                }
            });
            reader.setDaemon(true);
            reader.start();
        }

        void send(int packetId, byte[] payload) throws IOException {
            Protocol.writeFrame(socket.getOutputStream(), packetId, payload);
        }

        Protocol.Frame await(Predicate<Protocol.Frame> predicate, long timeoutMs)
                throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            List<Protocol.Frame> skipped = new ArrayList<>();
            try {
                while (System.currentTimeMillis() < deadline) {
                    Protocol.Frame frame = frames.poll(
                            Math.max(1, deadline - System.currentTimeMillis()),
                            TimeUnit.MILLISECONDS);
                    if (frame == null) {
                        break;
                    }
                    if (predicate.test(frame)) {
                        return frame;
                    }
                    skipped.add(frame);
                }
                return null;
            } finally {
                frames.addAll(skipped);
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static void serverTests() throws Exception {
        // 未加入連線先收席次狀態；JOIN 失敗保留連線可重試（v7.16）
        try (MarketServer server = new MarketServer(0, 2, 600, 500)) {
            server.start();
            int port = server.boundPort();
            check("server bound", port > 0);

            RawClient viewer = new RawClient(port);
            Protocol.Frame lobbyBefore = viewer.await(
                    f -> f.packetId() == Protocol.PKT_LOBBY_STATE, 3000);
            check("lobby state before join", lobbyBefore != null
                    && Protocol.decodeLobbyState(lobbyBefore.payload())
                            .hostCompanyId() == -1);

            RawClient bad = new RawClient(port);
            bad.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(2, 0, "bad")));
            Protocol.Frame err = bad.await(
                    f -> f.packetId() == Protocol.PKT_ERROR, 3000);
            check("version mismatch error", err != null
                    && Protocol.decodeError(err.payload()).errorCode()
                    == Protocol.ERR_VERSION_MISMATCH);

            RawClient host = new RawClient(port);
            host.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 3, "host")));
            Protocol.Frame joinResult = host.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000);
            check("host join result", joinResult != null
                    && Protocol.decodeJoinResult(joinResult.payload()).isHost());

            RawClient guest = new RawClient(port);
            guest.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 5, "guest")));
            Protocol.Frame guestResult = guest.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000);
            check("guest join result", guestResult != null
                    && !Protocol.decodeJoinResult(guestResult.payload()).isHost());

            // 大廳查看者即時看到席次被佔
            Protocol.Frame lobbyAfter = viewer.await(f -> {
                if (f.packetId() != Protocol.PKT_LOBBY_STATE) {
                    return false;
                }
                try {
                    return Protocol.decodeLobbyState(f.payload()).seatType()[3] == 1;
                } catch (IOException e) {
                    return false;
                }
            }, 3000);
            check("lobby viewer sees occupied seat", lobbyAfter != null);

            // ROUND_START 帶本回合生效模式
            Protocol.Frame startFrame = host.await(
                    f -> f.packetId() == Protocol.PKT_ROUND_START, 3000);
            check("roundStart carries activeMode", startFrame != null
                    && Protocol.decodeRoundStart(startFrame.payload()).activeMode() == 1);

            // 版本不符後同一連線改對版本可加入
            bad.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 9, "bad")));
            Protocol.Frame badResult = bad.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000);
            check("version mismatch retry same connection", badResult != null
                    && Protocol.decodeJoinResult(badResult.payload()).assignedId() == 9);
            bad.close();

            // 席次被佔：回錯誤但保留連線，換席可重試
            RawClient third = new RawClient(port);
            third.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 3, "third")));
            Protocol.Frame seatErr = third.await(
                    f -> f.packetId() == Protocol.PKT_ERROR, 3000);
            check("seat taken error", seatErr != null
                    && Protocol.decodeError(seatErr.payload()).errorCode()
                    == Protocol.ERR_SEAT_TAKEN);
            third.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 7, "third")));
            Protocol.Frame thirdResult = third.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000);
            check("seat taken retry same connection", thirdResult != null
                    && Protocol.decodeJoinResult(thirdResult.payload()).assignedId() == 7);

            host.send(Protocol.PKT_DECISION, Protocol.encodeDecision(
                    new Protocol.DecisionPacket(3, 37f, 1.5f, 0, 0)));
            Protocol.Frame ack = host.await(
                    f -> f.packetId() == Protocol.PKT_DECISION_ACK, 3000);
            check("decision ack", ack != null);

            host.send(Protocol.PKT_DECISION, Protocol.encodeDecision(
                    new Protocol.DecisionPacket(3, Float.NaN, 1.5f, 0, 0)));
            Protocol.Frame nanErr = host.await(f -> f.packetId() == Protocol.PKT_ERROR, 3000);
            check("NaN decision rejected", nanErr != null
                    && Protocol.decodeError(nanErr.payload()).errorCode()
                    == Protocol.ERR_INVALID_PARAM);

            guest.send(Protocol.PKT_CHAT,
                    Protocol.encodeChat(new Protocol.Chat(5, "hello all")));
            Protocol.Frame chat = host.await(f -> f.packetId() == Protocol.PKT_CHAT, 3000);
            check("chat broadcast", chat != null
                    && Protocol.decodeChat(chat.payload()).message().equals("hello all"));

            // 未加入的大廳查看者不收遊戲封包（聊天／回合／財報）
            Protocol.Frame leaked = viewer.await(f ->
                    f.packetId() == Protocol.PKT_CHAT
                            || f.packetId() == Protocol.PKT_ROUND_START
                            || f.packetId() == Protocol.PKT_MARKET_TICK, 700);
            check("lobby viewer receives no game packets", leaked == null);
            viewer.close();

            guest.send(Protocol.PKT_CHAT,
                    Protocol.encodeChat(new Protocol.Chat(-1, "spoof")));
            Protocol.Frame spoofErr = guest.await(
                    f -> f.packetId() == Protocol.PKT_ERROR, 3000);
            check("chat spoof rejected", spoofErr != null
                    && Protocol.decodeError(spoofErr.payload()).errorCode()
                    == Protocol.ERR_INVALID_PARAM);

            guest.send(Protocol.PKT_MODE_SWITCH,
                    Protocol.encodeModeSwitch(new Protocol.ModeSwitch(0)));
            Protocol.Frame modeErr = guest.await(
                    f -> f.packetId() == Protocol.PKT_ERROR, 3000);
            check("non-host mode switch rejected", modeErr != null
                    && Protocol.decodeError(modeErr.payload()).errorCode()
                    == Protocol.ERR_NOT_HOST);

            host.send(Protocol.PKT_HEARTBEAT, Protocol.encodeHeartbeat());
            Protocol.Frame heartbeat = host.await(
                    f -> f.packetId() == Protocol.PKT_HEARTBEAT, 3000);
            check("heartbeat echo", heartbeat != null);

            Protocol.Frame tick = host.await(
                    f -> f.packetId() == Protocol.PKT_MARKET_TICK, 8000);
            check("market tick broadcast", tick != null
                    && Protocol.decodeMarketTick(tick.payload()).fanCount() == 1_000_000);

            // 結算失敗復原
            server.setSimulationFailureForTest(true);
            Protocol.Frame simErr = host.await(f -> f.packetId() == Protocol.PKT_ERROR
                    && decodeErrorCode(f) == Protocol.ERR_SIMULATION_FAILED, 8000);
            check("simulation failure broadcast", simErr != null);
            Protocol.Frame roundStart = host.await(
                    f -> f.packetId() == Protocol.PKT_ROUND_START, 8000);
            check("round start after failure", roundStart != null);

            // 房主斷線移交
            host.close();
            Protocol.Frame left = guest.await(f -> {
                if (f.packetId() != Protocol.PKT_PLAYER_LEFT) {
                    return false;
                }
                try {
                    return Protocol.decodePlayerLeft(f.payload()).companyId() == 3;
                } catch (IOException e) {
                    return false;
                }
            }, 5000);
            check("player left host transfer", left != null
                    && Protocol.decodePlayerLeft(left.payload()).newHostId() == 5);

            server.shutdown();
            Protocol.Frame shutdownErr = guest.await(f -> f.packetId() == Protocol.PKT_ERROR
                    && decodeErrorCode(f) == Protocol.ERR_SERVER_SHUTDOWN, 5000);
            check("shutdown broadcast", shutdownErr != null);
            guest.close();
            third.close();
        }
    }

    private static void spectatorLeaveTests() throws Exception {
        try (MarketServer server = new MarketServer(0, 2, 1500, 500)) {
            server.start();
            int port = server.boundPort();
            RawClient host = new RawClient(port);
            host.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 3, "host")));
            check("spectator test host join", host.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000) != null);
            RawClient guest = new RawClient(port);
            guest.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 5, "guest")));
            check("spectator test guest join", guest.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000) != null);

            RawClient spec = new RawClient(port);
            spec.send(Protocol.PKT_JOIN, Protocol.encodeJoin(
                    new Protocol.Join(1, Protocol.SPECTATOR_ID, "spec")));
            Protocol.Frame specResult = spec.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000);
            check("spectator join result -2", specResult != null
                    && Protocol.decodeJoinResult(specResult.payload()).assignedId() == -2);
            check("spectator receives round start", spec.await(
                    f -> f.packetId() == Protocol.PKT_ROUND_START, 3000) != null);

            spec.send(Protocol.PKT_DECISION, Protocol.encodeDecision(
                    new Protocol.DecisionPacket(0, 37f, 1.5f, 0, 0)));
            Protocol.Frame specErr = spec.await(
                    f -> f.packetId() == Protocol.PKT_ERROR, 3000);
            check("spectator decision rejected", specErr != null
                    && Protocol.decodeError(specErr.payload()).errorCode()
                    == Protocol.ERR_INVALID_PARAM);

            guest.send(Protocol.PKT_CHAT,
                    Protocol.encodeChat(new Protocol.Chat(5, "hi spec")));
            check("spectator receives chat", spec.await(
                    f -> f.packetId() == Protocol.PKT_CHAT, 3000) != null);
            check("spectator receives market tick", spec.await(
                    f -> f.packetId() == Protocol.PKT_MARKET_TICK, 8000) != null);

            // 房主主動返回大廳：房主移交 guest，席次釋放可重加入
            host.send(Protocol.PKT_LEAVE, Protocol.encodeLeave());
            Protocol.Frame left = guest.await(f -> {
                if (f.packetId() != Protocol.PKT_PLAYER_LEFT) {
                    return false;
                }
                try {
                    return Protocol.decodePlayerLeft(f.payload()).companyId() == 3;
                } catch (IOException e) {
                    return false;
                }
            }, 3000);
            check("host leave transfers host", left != null
                    && Protocol.decodePlayerLeft(left.payload()).newHostId() == 5);
            host.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 3, "host")));
            Protocol.Frame rejoined = host.await(
                    f -> f.packetId() == Protocol.PKT_JOIN_RESULT, 3000);
            check("leave then rejoin same seat", rejoined != null
                    && Protocol.decodeJoinResult(rejoined.payload()).assignedId() == 3);

            // 觀戰者返回大廳後可改加入席次
            spec.send(Protocol.PKT_LEAVE, Protocol.encodeLeave());
            spec.send(Protocol.PKT_JOIN,
                    Protocol.encodeJoin(new Protocol.Join(1, 7, "spec")));
            Protocol.Frame specJoined = spec.await(f -> {
                if (f.packetId() != Protocol.PKT_JOIN_RESULT) {
                    return false;
                }
                try {
                    return Protocol.decodeJoinResult(f.payload()).assignedId() == 7;
                } catch (IOException e) {
                    return false;
                }
            }, 3000);
            check("spectator leave then join seat", specJoined != null);
            host.close();
            guest.close();
            spec.close();
        }
    }

    // ---------- NetworkClient（派送器 + 送出回傳） ----------

    private static void networkClientTests() throws Exception {
        try (MarketServer server = new MarketServer(0, 2, 5000, 500)) {
            server.start();
            CountDownLatch lobbyLatch = new CountDownLatch(1);
            CountDownLatch joinLatch = new CountDownLatch(1);
            CountDownLatch ackLatch = new CountDownLatch(1);
            AtomicReference<Protocol.JoinResult> joinRef = new AtomicReference<>();
            NetworkClient client = new NetworkClient(new NetworkClient.Listener() {
                @Override
                public void onLobbyState(Protocol.LobbyState state) {
                    lobbyLatch.countDown();
                }

                @Override
                public void onJoinResult(Protocol.JoinResult result) {
                    joinRef.set(result);
                    joinLatch.countDown();
                }

                @Override
                public void onDecisionAck(Protocol.DecisionAck ack) {
                    ackLatch.countDown();
                }
            });
            client.connect("127.0.0.1", server.boundPort());
            check("network client lobby before join",
                    lobbyLatch.await(3, TimeUnit.SECONDS));
            check("network client join sent", client.join(3, "nc"));
            check("network client join result",
                    joinLatch.await(3, TimeUnit.SECONDS)
                            && joinRef.get() != null && joinRef.get().assignedId() == 3);
            check("network client decision sent",
                    client.sendDecision(3, 37f, 1.5f, 0, 0));
            check("network client decision ack", ackLatch.await(3, TimeUnit.SECONDS));
            client.close();
            check("network client send after close fails",
                    !client.sendChat(3, "x") && !client.join(5, "nc")
                            && !client.sendDecision(3, 37f, 1.5f, 0, 0)
                            && !client.sendModeSwitch(0));
        }
    }

    private static int decodeErrorCode(Protocol.Frame frame) {
        try {
            return Protocol.decodeError(frame.payload()).errorCode();
        } catch (IOException e) {
            return -1;
        }
    }
}
