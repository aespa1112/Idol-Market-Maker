package com.idolmarketmaker.server;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.Protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 權威市場狀態與四階段回合狀態機（規格 §2.3、§3.1、§3.4(3)、§5）。
 *
 * <p>所有 public 方法皆 {@code synchronized}：原子搶位、決策寫入與結算寫回
 * 都在同一把鎖下完成；耗時的模擬計算由 {@link MarketServer} 在鎖外執行，
 * 只透過 {@link #lockForSimulation()} 取得深拷貝快照、再以
 * {@link #applyResult(Snapshot, double[], double[], int)} 短鎖寫回。</p>
 *
 * <p>設計取捨（任務允許擇一處，於此明示）：</p>
 * <ul>
 *   <li>斷線後 {@code playerNames} 清空為 {@code ""}，避免大廳誤認原玩家仍在線；
 *       席次標記 {@code seatType=2}（AI 託管）保留可搶位語義。</li>
 *   <li>房主斷線移交：依 companyId 升序找「下一位」在線真人（大於原房主者優先，
 *       無則繞回最小 companyId 者）；皆無真人時 host 為 -1。</li>
 *   <li>LOCKED/SIMULATING/BROADCAST 期間決策排入 nextRoundBuffer，
 *       {@code acceptedRound = round + 1}；Round 12 鎖定期回報 13 表示「下局」，
 *       但賽季結束 reset 會清空 buffer，玩家須於新局重新 JOIN 後再提交。</li>
 *   <li>LOBBY_WAIT / GAME_OVER 期間決策直接拒絕（v7.16）：
 *       此時排入 buffer 只會被 reset 清空，ACK 卻宣稱「下一回合生效」，
 *       誤導玩家以為決策已登記；拒絕並回 ERR_INVALID_PARAM 較誠實。</li>
 *   <li>{@link #lockForSimulation()} 一步完成 LOCKED → SIMULATING：
 *       鎖定與快照在同一 synchronized 區塊內原子完成，對外可測的相位為
 *       SIMULATING；期間新決策一律排入 buffer，不會改動已鎖定快照。</li>
 *   <li>鎖定時對所有最終決策再以當下現金 clamp 一次（冪等）：buffer 決策是
 *       以上一回合現金裁剪的，結算後現金可能下降，須確保生效值可負擔。</li>
 *   <li>reset 保留模式設定：{@code activeMode = pendingMode}，
 *       房主先前切換的算力模式不因開新局而遺失。</li>
 * </ul>
 */
public final class MarketState {

    /** 回合相位（規格 §2.3 狀態機，含大廳等待與賽季結束展示）。 */
    public enum Phase {
        LOBBY_WAIT, DECIDING, LOCKED, SIMULATING, BROADCAST, GAME_OVER
    }

    /** join 結果；失敗時 assignedId=-1、errorCode 為 Protocol 錯誤碼，成功 errorCode=0。 */
    public record JoinOutcome(int assignedId, boolean isHost, int errorCode) {
    }

    /** 決策受理結果；budget/quality 為 clamp 後實際生效值。 */
    public record Ack(int acceptedRound, boolean queuedForNext, double budget, double quality) {
    }

    /**
     * 鎖定後供模擬引擎使用的深拷貝快照。陣列皆為副本，
     * 模擬期間玩家提交的新決策只進 buffer，不影響本快照。
     */
    public record Snapshot(long gameId, int round, int activeMode,
                           GameConfig.Decision[] decisions, double[] costs,
                           double[] cashBefore, double[] prevHeadShare) {
    }

    private static final int N = GameConfig.NUM_COMPANIES;

    private final Random random = new Random();

    private long gameId = 1L;
    private int round = 1;
    private Phase phase = Phase.LOBBY_WAIT;

    private final double[] cash = new double[N];
    private final double[] prices = new double[N];
    private final double[] cumRev = new double[N];
    private final double[] prevHeadShare = new double[N];

    /** 0=空位、1=真人玩家、2=AI 託管（規格 §5.2 PKT_LOBBY_STATE）。 */
    private final byte[] seatType = new byte[N];
    private final String[] playerNames = new String[N];
    private int hostCompanyId = -1;

    /** 最近一次 ROUND_START 生效的算力模式（0=單執行緒、1=多執行緒）。 */
    private int activeMode = 1;
    /** 房主已請求、將於下一回合 ROUND_START 生效的模式。 */
    private int pendingMode = 1;

    /** priceHistory[0]=初始股價，[k]=Round k 結算後股價（historyLen ≤ 13）。 */
    private final List<float[]> priceHistory = new ArrayList<>();

    private GameConfig.Decision[] currentDecisions = new GameConfig.Decision[N];
    private final GameConfig.Decision[] nextRoundBuffer = new GameConfig.Decision[N];
    private final GameConfig.Decision[] lastDecisions = new GameConfig.Decision[N];

    private volatile boolean variedAi;

    /** v7.17 選配特性化 AI（預設 false＝基準 AI，校準不變）。 */
    public void setVariedAi(boolean variedAi) {
        this.variedAi = variedAi;
    }

    public boolean variedAi() {
        return variedAi;
    }

    public MarketState() {
        initSeasonFields();
    }

    /** 初始化單一賽季的帳務/席次/決策欄位（不動 gameId 與模式設定）。 */
    private void initSeasonFields() {
        round = 1;
        phase = Phase.LOBBY_WAIT;
        Arrays.fill(cash, GameConfig.INITIAL_CASH);
        Arrays.fill(prices, GameConfig.INITIAL_PRICE);
        Arrays.fill(cumRev, 0.0);
        Arrays.fill(prevHeadShare, 1.0 / N);
        Arrays.fill(seatType, (byte) 0);
        Arrays.fill(playerNames, "");
        hostCompanyId = -1;
        Arrays.fill(currentDecisions, null);
        Arrays.fill(nextRoundBuffer, null);
        Arrays.fill(lastDecisions, null);
        priceHistory.clear();
        float[] initial = new float[N];
        Arrays.fill(initial, (float) GameConfig.INITIAL_PRICE);
        priceHistory.add(initial);
    }

    // ------------------------------------------------------------------
    // 席次與房主
    // ------------------------------------------------------------------

    /**
     * 原子搶位。companyId=-1 時隨機選 seatType!=1 的席次（空位或 AI 託管）；
     * 0..10 時該席為真人佔用回 ERR_SEAT_TAKEN；其他值回 ERR_INVALID_PARAM。
     * 首位成功加入者（host==-1 時）成為房主。
     */
    public synchronized JoinOutcome join(int companyId, String name) {
        int assigned;
        if (companyId == -1) {
            int[] candidates = new int[N];
            int count = 0;
            for (int i = 0; i < N; i++) {
                if (seatType[i] != 1) {
                    candidates[count++] = i;
                }
            }
            if (count == 0) {
                return new JoinOutcome(-1, false, Protocol.ERR_SEAT_TAKEN);
            }
            assigned = candidates[random.nextInt(count)];
        } else if (companyId >= 0 && companyId < N) {
            if (seatType[companyId] == 1) {
                return new JoinOutcome(-1, false, Protocol.ERR_SEAT_TAKEN);
            }
            assigned = companyId;
        } else {
            return new JoinOutcome(-1, false, Protocol.ERR_INVALID_PARAM);
        }
        seatType[assigned] = 1;
        playerNames[assigned] = (name == null) ? "" : name;
        boolean isHost = false;
        if (hostCompanyId == -1) {
            hostCompanyId = assigned;
            isHost = true;
        }
        return new JoinOutcome(assigned, isHost, 0);
    }

    /**
     * 玩家離開：原為真人席次時標記 seatType=2（AI 接管）並清空顯示名稱
     * （取捨見類別註解）。若為房主，依 companyId 升序移交下一位在線真人
     * （繞回最小者）；無真人時 host=-1。回傳移交後的新 hostCompanyId
     * （非房主離開時回傳不變的當前房主，符合 PKT_PLAYER_LEFT 語義）。
     */
    public synchronized int leave(int companyId) {
        if (companyId < 0 || companyId >= N) {
            return hostCompanyId;
        }
        if (seatType[companyId] == 1) {
            seatType[companyId] = 2;
            playerNames[companyId] = "";
        }
        if (hostCompanyId == companyId) {
            int next = -1;
            for (int step = 1; step <= N; step++) {
                int candidate = (companyId + step) % N;
                if (seatType[candidate] == 1) {
                    next = candidate;
                    break;
                }
            }
            hostCompanyId = next;
        }
        return hostCompanyId;
    }

    public synchronized boolean isHost(int companyId) {
        return hostCompanyId != -1 && companyId == hostCompanyId;
    }

    // ------------------------------------------------------------------
    // 決策提交與回合推進
    // ------------------------------------------------------------------

    /**
     * 提交決策（Last-Write-Wins）。驗證 strategyId 0..3、ecoFlag 0/1、
     * budget/quality 有限值，非法拋 {@link IllegalArgumentException}
     * （由 server 轉 ERR_INVALID_PARAM；有限值超範圍不拋，交 clampDecision 裁剪）。
     * DECIDING 時寫入本回合；LOCKED/SIMULATING/BROADCAST 排入
     * nextRoundBuffer；LOBBY_WAIT/GAME_OVER 拋 {@link IllegalStateException}
     * 拒絕（見類別註解）。
     */
    public synchronized Ack submitDecision(int companyId, GameConfig.Decision raw) {
        if (companyId < 0 || companyId >= N) {
            throw new IllegalArgumentException("companyId out of range: " + companyId);
        }
        if (raw == null) {
            throw new IllegalArgumentException("decision is null");
        }
        if (raw.strategyId() < 0 || raw.strategyId() > 3) {
            throw new IllegalArgumentException("strategyId out of range: " + raw.strategyId());
        }
        if (raw.ecoFlag() != 0 && raw.ecoFlag() != 1) {
            throw new IllegalArgumentException("ecoFlag must be 0 or 1: " + raw.ecoFlag());
        }
        if (!Double.isFinite(raw.budget()) || !Double.isFinite(raw.quality())) {
            throw new IllegalArgumentException("budget/quality must be finite");
        }
        GameConfig.Decision clamped = GameConfig.clampDecision(
                companyId, cash[companyId], raw.budget(), raw.quality(),
                raw.strategyId(), raw.ecoFlag());
        switch (phase) {
            case DECIDING -> {
                currentDecisions[companyId] = clamped;
                return new Ack(round, false, clamped.budget(), clamped.quality());
            }
            case LOCKED, SIMULATING, BROADCAST -> {
                nextRoundBuffer[companyId] = clamped;
                // Round 12 時 acceptedRound=13 表示下局（reset 會清空，須重新提交）。
                return new Ack(round + 1, true, clamped.budget(), clamped.quality());
            }
            default -> throw new IllegalStateException(
                    "decision not accepted in phase " + phase);
        }
    }

    /**
     * 開始一個 DECIDING 回合：pendingMode 生效為 activeMode，
     * nextRoundBuffer 合併為本回合預設決策（之後新提交直接覆蓋），buffer 清空。
     * 未提交席次保留 null，待鎖定時補齊（沿用上回合或 AI）。
     */
    public synchronized void beginRound() {
        phase = Phase.DECIDING;
        activeMode = pendingMode;
        GameConfig.Decision[] merged = new GameConfig.Decision[N];
        for (int i = 0; i < N; i++) {
            merged[i] = nextRoundBuffer[i];
            nextRoundBuffer[i] = null;
        }
        currentDecisions = merged;
    }

    /**
     * 鎖定本回合並產生模擬快照：相位一步由 DECIDING 經 LOCKED 進入
     * SIMULATING（原子完成，對外可測為 SIMULATING）。
     * 每社決策補齊優先序：本回合提交（含 buffer 合併）&gt; 真人沿用上回合
     * （再 clamp）&gt; AI 決策。最終決策一律以當下現金再 clamp 一次，
     * 成本以 costFor 計算，並記錄為 lastDecisions。
     */
    public synchronized Snapshot lockForSimulation() {
        phase = Phase.LOCKED;
        GameConfig.Decision[] decisions = new GameConfig.Decision[N];
        double[] costs = new double[N];
        for (int i = 0; i < N; i++) {
            GameConfig.Decision d = currentDecisions[i];
            if (d == null && seatType[i] == 1 && lastDecisions[i] != null) {
                d = lastDecisions[i];
            }
            if (d == null) {
                d = variedAi ? GameConfig.variedAiDecision(i, round, cash[i])
                        : GameConfig.aiDecision(i, round, cash[i]);
            }
            d = GameConfig.clampDecision(i, cash[i], d.budget(), d.quality(),
                    d.strategyId(), d.ecoFlag());
            decisions[i] = d;
            costs[i] = GameConfig.costFor(i, cash[i], d);
            lastDecisions[i] = d;
        }
        Snapshot snapshot = new Snapshot(gameId, round, activeMode,
                decisions.clone(), costs.clone(), cash.clone(), prevHeadShare.clone());
        phase = Phase.SIMULATING;
        return snapshot;
    }

    /**
     * 結算寫回（規格 §3.4(3)）：現金、累計營收、相對獲利股價、
     * prevHeadShare 與 priceHistory 一併更新，相位進入 BROADCAST。
     */
    public synchronized void applyResult(Snapshot s, double[] revenues, double[] heads, int fanCount) {
        if (s == null || revenues == null || heads == null
                || revenues.length != N || heads.length != N || fanCount <= 0) {
            throw new IllegalArgumentException("invalid simulation result");
        }
        double[] costs = s.costs();
        double profitSum = 0.0;
        for (int i = 0; i < N; i++) {
            profitSum += revenues[i] - costs[i];
        }
        double meanProfit = profitSum / N;
        float[] row = new float[N];
        for (int i = 0; i < N; i++) {
            double profit = revenues[i] - costs[i];
            cash[i] = Math.max(0.0, cash[i] - costs[i] + revenues[i]);
            cumRev[i] += revenues[i];
            double profitDev = GameConfig.clamp((profit - meanProfit) / 40.0, -2.0, 2.0);
            double cashScore = GameConfig.clamp(
                    Math.log(Math.max(cash[i], 1.0) / GameConfig.INITIAL_CASH), -1.5, 1.5);
            double rate = GameConfig.clamp(0.12 * profitDev + GameConfig.RATE_CASH_COEF * cashScore, -0.25, 0.25);
            prices[i] = GameConfig.clamp(prices[i] * (1.0 + rate), 10.0, 9999.0);
            prevHeadShare[i] = heads[i] / fanCount;
            row[i] = (float) prices[i];
        }
        priceHistory.add(row);
        phase = Phase.BROADCAST;
    }

    /**
     * 廣播完成後推進：Round &gt;= 12 進入 GAME_OVER 回傳 true；
     * 否則 round++ 並 beginRound() 回傳 false。
     */
    public synchronized boolean advanceAfterBroadcast() {
        if (round >= GameConfig.TOTAL_ROUNDS) {
            phase = Phase.GAME_OVER;
            return true;
        }
        round++;
        beginRound();
        return false;
    }

    /**
     * 結算失敗復原（規格 §2.3）：現金/股價/cumRev 維持結算前不動，
     * round 遞增視為該回合跳過、不重試。原 Round 12 失敗時 round 變 13
     * 並直接 GAME_OVER 回傳 true；否則 beginRound()（pendingMode 保留並
     * 於此生效，buffer 決策合併）回傳 false。
     */
    public synchronized boolean failRound() {
        round++;
        if (round > GameConfig.TOTAL_ROUNDS) {
            phase = Phase.GAME_OVER;
            return true;
        }
        beginRound();
        return false;
    }

    /**
     * 開新賽季：gameId++、帳務與席次全數重置、host=-1、決策清空、
     * priceHistory 回到初始一列。模式設定保留（activeMode=pendingMode）。
     * 真人 TCP 連線由 server 保留，玩家須重新 JOIN 搶位。
     */
    public synchronized void resetForNewSeason() {
        gameId++;
        initSeasonFields();
        activeMode = pendingMode;
    }

    /** 房主請求切換算力模式；於下一回合 beginRound() 生效。 */
    public synchronized void requestModeSwitch(int mode) {
        if (mode != 0 && mode != 1) {
            throw new IllegalArgumentException("parallelMode must be 0 or 1: " + mode);
        }
        pendingMode = mode;
    }

    /**
     * 最終排名（規格 §2.3）：股價降序 → 現金降序 → 累計營收降序 →
     * companyId 升序，確保完全確定性。
     */
    public synchronized int[] ranking() {
        Integer[] ids = new Integer[N];
        for (int i = 0; i < N; i++) {
            ids[i] = i;
        }
        Arrays.sort(ids, (a, b) -> {
            int c = Double.compare(prices[b], prices[a]);
            if (c != 0) return c;
            c = Double.compare(cash[b], cash[a]);
            if (c != 0) return c;
            c = Double.compare(cumRev[b], cumRev[a]);
            if (c != 0) return c;
            return Integer.compare(a, b);
        });
        int[] ranked = new int[N];
        for (int i = 0; i < N; i++) {
            ranked[i] = ids[i];
        }
        return ranked;
    }

    // ------------------------------------------------------------------
    // Getters（陣列一律回傳 clone，避免外部竄改權威狀態）
    // ------------------------------------------------------------------

    public synchronized long gameId() {
        return gameId;
    }

    public synchronized int round() {
        return round;
    }

    public synchronized Phase phase() {
        return phase;
    }

    public synchronized int hostCompanyId() {
        return hostCompanyId;
    }

    public synchronized int activeMode() {
        return activeMode;
    }

    public synchronized int pendingMode() {
        return pendingMode;
    }

    public synchronized double[] cash() {
        return cash.clone();
    }

    public synchronized double[] prices() {
        return prices.clone();
    }

    public synchronized double[] cumRev() {
        return cumRev.clone();
    }

    public synchronized double[] prevHeadShare() {
        return prevHeadShare.clone();
    }

    public synchronized byte[] seatTypes() {
        return seatType.clone();
    }

    public synchronized String[] playerNames() {
        return playerNames.clone();
    }

    /** 深拷貝的股價歷史（float[historyLen][11]）。 */
    public synchronized float[][] priceHistory() {
        float[][] copy = new float[priceHistory.size()][];
        for (int i = 0; i < copy.length; i++) {
            copy[i] = priceHistory.get(i).clone();
        }
        return copy;
    }
}
