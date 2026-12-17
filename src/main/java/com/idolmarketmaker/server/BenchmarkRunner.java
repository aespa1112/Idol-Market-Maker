package com.idolmarketmaker.server;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.GameConfig.Decision;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 離線效能基準、策略支配性掃描與平衡性掃描工具（規格 §7.2/§7.3）。
 *
 * <p>預設執行：指定粉絲規模的單／多執行緒基準（5 回合暖機丟棄 + 15 回合量測，
 * 中位數與 IQR）、確定性策略支配性掃描（閉式期望值）、全員對稱策略對照，
 * 並輸出 Markdown 摘要表與 CSV 原始數據（fans,mode,round,isWarmup,computeMs,exitRate）。
 * 1,000 局 AI 自對弈平衡掃描以 {@code --balance-games=1000} 啟用（100,000 粉絲規模，
 * 耗時較長，故不列入預設）。</p>
 */
public final class BenchmarkRunner {

    private BenchmarkRunner() {
    }

    public static void main(String[] args) throws IOException {
        int cores = Runtime.getRuntime().availableProcessors();
        int fans = GameConfig.DEFAULT_NUM_FANS;
        boolean quick = false;
        boolean dominance = true;
        int balanceGames = 0;
        Path csv = Path.of("benchmark-results.csv");
        for (String arg : args) {
            if (arg.startsWith("--cores=")) {
                cores = Integer.parseInt(arg.substring("--cores=".length()));
            } else if (arg.startsWith("--fans=")) {
                fans = Integer.parseInt(arg.substring("--fans=".length()));
            } else if (arg.equals("--quick")) {
                quick = true;
            } else if (arg.equals("--skip-dominance")) {
                dominance = false;
            } else if (arg.startsWith("--balance-games=")) {
                balanceGames = Integer.parseInt(arg.substring("--balance-games=".length()));
            } else if (arg.startsWith("--csv=")) {
                csv = Path.of(arg.substring("--csv=".length()));
            } else {
                System.err.println("未知參數: " + arg);
                System.err.println("用法: BenchmarkRunner [--cores=N] [--fans=N] [--quick] "
                        + "[--skip-dominance] [--balance-games=N] [--csv=path]");
                System.exit(2);
            }
        }
        cores = Math.max(1, cores);
        fans = Math.max(16, fans);

        System.out.println("# Idol Market Maker Benchmark");
        System.out.println();
        System.out.printf(Locale.ROOT,
                "- JDK: %s%n- OS: %s %s%n- 邏輯執行緒 cores: %d%n- maxMemory: %.0f MB%n",
                System.getProperty("java.version"), System.getProperty("os.name"),
                System.getProperty("os.arch"), cores,
                Runtime.getRuntime().maxMemory() / 1048576.0);
        System.out.println("- 實體核心數 p_phys 無法由 JVM 可靠取得；E_phys 以 cores 代入，"
                + "若 cores > p_phys（超線程），E_phys > 1 屬合理物理現象，不視為測量錯誤。");
        System.out.println();

        List<String> csvRows = new ArrayList<>();
        csvRows.add("fans,mode,round,isWarmup,computeMs,exitRate");
        runBenchmark(fans, cores, quick ? 1 : 5, quick ? 3 : 15, csvRows);
        Files.write(csv, csvRows, StandardCharsets.UTF_8);
        System.out.println("CSV 原始數據已寫入 " + csv.toAbsolutePath());
        System.out.println();

        if (dominance) {
            runDominanceScan();
            runSymmetricScan();
        }
        if (balanceGames > 0) {
            runBalanceScan(balanceGames, cores);
        }
    }

    // ---------- 效能基準 ----------

    private static void runBenchmark(int fans, int cores, int warmup, int measured,
                                     List<String> csvRows) {
        Decision[] decisions = new Decision[GameConfig.NUM_COMPANIES];
        double[] prevShare = new double[GameConfig.NUM_COMPANIES];
        for (int i = 0; i < decisions.length; i++) {
            decisions[i] = GameConfig.aiDecision(i, 1, GameConfig.INITIAL_CASH);
            prevShare[i] = 1.0 / GameConfig.NUM_COMPANIES;
        }
        double[] median = new double[2];
        double[] iqr = new double[2];
        try (SimulationEngine engine = new SimulationEngine(fans, cores)) {
            for (int mode = 0; mode <= 1; mode++) {
                boolean parallel = mode == 1;
                double[] times = new double[measured];
                for (int r = 1; r <= warmup + measured; r++) {
                    long t0 = System.nanoTime();
                    SimulationEngine.Result res = engine.simulate(
                            1L, r, decisions, prevShare, parallel, true, false);
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    boolean isWarmup = r <= warmup;
                    csvRows.add(String.format(Locale.ROOT, "%d,%d,%d,%s,%.3f,%.6f",
                            fans, mode, r, isWarmup, ms, res.exitRate()));
                    if (!isWarmup) {
                        times[r - warmup - 1] = ms;
                    }
                }
                Arrays.sort(times);
                median[mode] = percentile(times, 50);
                iqr[mode] = percentile(times, 75) - percentile(times, 25);
            }
        }
        double speedup = median[1] > 0 ? median[0] / median[1] : 0;
        System.out.println("## 效能基準（暖機 " + warmup + " 回合丟棄、量測 " + measured + " 回合）");
        System.out.println();
        System.out.println("| 粉絲規模 | 單執行緒中位數 T1 (ms) | IQR | 多執行緒中位數 Tp (ms) | IQR "
                + "| Speedup | E_pool | E_phys(以 cores 代入) | 廣播幀長 |");
        System.out.println("|---:|---:|---:|---:|---:|---:|---:|---:|---:|");
        System.out.printf(Locale.ROOT, "| %,d | %.2f | %.2f | %.2f | %.2f | %.2fx | %.1f%% | %.1f%% | 154 B |%n",
                fans, median[0], iqr[0], median[1], iqr[1], speedup,
                speedup / cores * 100, speedup / cores * 100);
        System.out.println();
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        double idx = p / 100.0 * (sorted.length - 1);
        int lo = (int) Math.floor(idx);
        int hi = Math.min(sorted.length - 1, lo + 1);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - lo);
    }

    // ---------- 閉式期望值模型（支配性／對稱掃描） ----------

    /** 一局閉式模擬結果。 */
    private record ClosedFormResult(double[] finalPrices, double[] finalCash,
                                    int saturatedRounds, int totalRounds,
                                    int maxConsecutiveCap) {
    }

    @FunctionalInterface
    private interface DecisionPolicy {
        Decision decide(int company, int round, double cash);
    }

    /**
     * 同質化（關閉被動加成）、關閉共同衝擊與輿情、關閉個體雜訊的閉式期望值模擬：
     * 同族群粉絲完全同質，每回合以 3x11 Softmax 精確求期望營收與人數。
     */
    private static ClosedFormResult closedFormGame(DecisionPolicy[] policies) {
        int n = GameConfig.NUM_COMPANIES;
        double[] cash = new double[n];
        double[] prices = new double[n];
        double[] prevShare = new double[n];
        Arrays.fill(cash, GameConfig.INITIAL_CASH);
        Arrays.fill(prices, GameConfig.INITIAL_PRICE);
        Arrays.fill(prevShare, 1.0 / n);
        double[] spendMean = {0.00054, 0.00024, 0.00054};
        int saturated = 0;
        int[] consecutiveCap = new int[n];
        int maxConsecutiveCap = 0;
        for (int round = 1; round <= GameConfig.TOTAL_ROUNDS; round++) {
            Decision[] decisions = new Decision[n];
            double[] costs = new double[n];
            for (int i = 0; i < n; i++) {
                decisions[i] = policies[i].decide(i, round, cash[i]);
                costs[i] = homogeneousCost(cash[i], decisions[i]);
            }
            double[][] baseU = new double[3][n];
            for (int g = 0; g < 3; g++) {
                for (int i = 0; i < n; i++) {
                    double loyalty = GameConfig.clamp(
                            GameConfig.LOYALTY_GAIN * (prevShare[i] - 1.0 / n),
                            GameConfig.LOYALTY_FLOOR, GameConfig.LOYALTY_CAP);
                    baseU[g][i] = GameConfig.GROUP_WB[g] * Math.log1p(decisions[i].budget())
                            + GameConfig.GROUP_WQ[g] * decisions[i].quality()
                            + GameConfig.STRATEGY_UTILITY[decisions[i].strategyId()][g]
                            + loyalty;
                }
            }
            double[] revenues = new double[n];
            double[] heads = new double[n];
            Arrays.fill(revenues, GameConfig.baseRevFor(decisions)); // v7.15 全場平均掛鉤保底
            for (int g = 0; g < 3; g++) {
                double max = GameConfig.OUTSIDE_UTILITY[g];
                for (int i = 0; i < n; i++) {
                    max = Math.max(max, baseU[g][i]);
                }
                double denom = Math.exp(GameConfig.OUTSIDE_UTILITY[g] - max);
                double[] exp = new double[n];
                for (int i = 0; i < n; i++) {
                    exp[i] = Math.exp(baseU[g][i] - max);
                    denom += exp[i];
                }
                double groupFans = GameConfig.GROUP_SHARE[g] * GameConfig.DEFAULT_NUM_FANS;
                for (int i = 0; i < n; i++) {
                    double p = exp[i] / denom;
                    revenues[i] += groupFans * spendMean[g] * p;
                    heads[i] += groupFans * p;
                }
            }
            double meanProfit = 0;
            double[] profits = new double[n];
            for (int i = 0; i < n; i++) {
                profits[i] = revenues[i] - costs[i];
                meanProfit += profits[i] / n;
            }
            for (int i = 0; i < n; i++) {
                cash[i] = Math.max(0, cash[i] - costs[i] + revenues[i]);
                double profitDevRaw = (profits[i] - meanProfit) / 40.0;
                if (Math.abs(profitDevRaw) >= 2.0) {
                    saturated++;
                }
                double profitDev = GameConfig.clamp(profitDevRaw, -2.0, 2.0);
                double cashScore = GameConfig.clamp(
                        Math.log(Math.max(cash[i], 1.0) / GameConfig.INITIAL_CASH), -1.5, 1.5);
                double rate = GameConfig.clamp(0.12 * profitDev + GameConfig.RATE_CASH_COEF * cashScore, -0.25, 0.25);
                if (Math.abs(rate) >= 0.25) {
                    consecutiveCap[i]++;
                    maxConsecutiveCap = Math.max(maxConsecutiveCap, consecutiveCap[i]);
                } else {
                    consecutiveCap[i] = 0;
                }
                prices[i] = GameConfig.clamp(prices[i] * (1 + rate), 10.0, 9999.0);
                prevShare[i] = heads[i] / GameConfig.DEFAULT_NUM_FANS;
            }
        }
        return new ClosedFormResult(prices, cash, saturated,
                GameConfig.TOTAL_ROUNDS * n, maxConsecutiveCap);
    }

    /**
     * 同質化成本：與 {@link GameConfig#costFor} 相同分段，但製作費率一律 1.0，
     * 確保 CUBE 成本減免等被動不滲入同質化掃描（規格 §7.3）。
     */
    private static double homogeneousCost(double cash, Decision d) {
        if (cash < 5.0) {
            return Math.max(0.0, Math.min(GameConfig.ECO_OPEX, 0.5 * cash));
        }
        if (d.ecoFlag() == 1) {
            return GameConfig.ECO_OPEX;
        }
        double raw = d.budget()
                + d.quality() * 2.5 * GameConfig.STRAT_COST_MULT[d.strategyId()];
        return Math.min(cash, Math.max(GameConfig.ECO_OPEX, raw));
    }

    private static DecisionPolicy baselinePolicy() {
        return (company, round, cash) -> GameConfig.aiDecision(company, round, cash);
    }

    private static DecisionPolicy fixedBudgetPolicy(double budget) {
        return (company, round, cash) -> GameConfig.clampDecision(
                company, cash, budget, 1.5, (round + company) % 4, 0);
    }

    private static void runDominanceScan() {
        int tested = GameConfig.NUM_COMPANIES - 1;
        String[] names = {"每回合休團", "零投入最低品質", "基準 AI（37M）",
                "積極投入（52M）", "固定 75M", "每回合 All-in"};
        DecisionPolicy[] testedPolicies = {
                (c, r, cash) -> new Decision(0, 0, (r + c) % 4, 1),
                (c, r, cash) -> GameConfig.clampDecision(c, cash, 0, 0.5, (r + c) % 4, 0),
                baselinePolicy(),
                fixedBudgetPolicy(52),
                fixedBudgetPolicy(75),
                (c, r, cash) -> GameConfig.clampDecision(c, cash, cash, 1.5, (r + c) % 4, 0),
        };
        System.out.println("## 策略支配性掃描（同質化、關閉衝擊與事件、閉式期望值）");
        System.out.println();
        System.out.println("| 第 11 席策略 | 期末股價 | 期末現金 (M) |");
        System.out.println("|---|---:|---:|");
        double[] finals = new double[names.length];
        int saturated = 0;
        int total = 0;
        int maxCap = 0;
        for (int s = 0; s < names.length; s++) {
            DecisionPolicy[] policies = new DecisionPolicy[GameConfig.NUM_COMPANIES];
            Arrays.fill(policies, baselinePolicy());
            policies[tested] = testedPolicies[s];
            ClosedFormResult res = closedFormGame(policies);
            finals[s] = res.finalPrices()[tested];
            saturated += res.saturatedRounds();
            total += res.totalRounds();
            maxCap = Math.max(maxCap, res.maxConsecutiveCap());
            System.out.printf(Locale.ROOT, "| %s | %.1f | %.1f |%n",
                    names[s], finals[s], res.finalCash()[tested]);
        }
        double bestBudget = 0;
        double bestPrice = -1;
        double[] scanBudgets = new double[26];
        double[] scanPrices = new double[26];
        int scanIndex = 0;
        for (double b = 0; b <= 100; b += 4) {
            DecisionPolicy[] policies = new DecisionPolicy[GameConfig.NUM_COMPANIES];
            Arrays.fill(policies, baselinePolicy());
            policies[tested] = fixedBudgetPolicy(b);
            ClosedFormResult res = closedFormGame(policies);
            saturated += res.saturatedRounds();
            total += res.totalRounds();
            maxCap = Math.max(maxCap, res.maxConsecutiveCap());
            scanBudgets[scanIndex] = b;
            scanPrices[scanIndex] = res.finalPrices()[tested];
            scanIndex++;
            if (res.finalPrices()[tested] > bestPrice) {
                bestPrice = res.finalPrices()[tested];
                bestBudget = b;
            }
        }
        System.out.printf(Locale.ROOT, "| 連續掃描 argmax | %.0fM → %.1f | - |%n", bestBudget, bestPrice);
        System.out.println();
        boolean degenerateNotArgmax = finals[0] < bestPrice && finals[1] < bestPrice
                && finals[5] < bestPrice;
        // v7.13 平台容差：內點 argmax 直接通過；邊界 argmax 則要求最高值 0.5% 內的
        // 平台涵蓋內點，且邊界值不超過平台內點最高值 0.5%。
        double plateauThreshold = bestPrice * 0.995;
        double plateauMinBudget = Double.NaN;
        double plateauMaxBudget = Double.NaN;
        double bestInteriorBudget = Double.NaN;
        double bestInteriorPrice = -1;
        for (int i = 0; i < scanIndex; i++) {
            if (scanPrices[i] >= plateauThreshold) {
                if (Double.isNaN(plateauMinBudget)) {
                    plateauMinBudget = scanBudgets[i];
                }
                plateauMaxBudget = scanBudgets[i];
            }
            if (scanBudgets[i] > 0 && scanBudgets[i] < 100
                    && scanPrices[i] > bestInteriorPrice) {
                bestInteriorPrice = scanPrices[i];
                bestInteriorBudget = scanBudgets[i];
            }
        }
        boolean interiorArgmax = bestBudget > 0 && bestBudget < 100;
        boolean plateauIncludesInterior = !Double.isNaN(plateauMinBudget)
                && plateauMinBudget < 100 && plateauMaxBudget > 0
                && bestInteriorPrice >= plateauThreshold;
        double boundaryExcessPercent = bestInteriorPrice > 0
                ? (bestPrice / bestInteriorPrice - 1.0) * 100.0 : Double.POSITIVE_INFINITY;
        boolean plateauTolerance = !interiorArgmax && plateauIncludesInterior
                && boundaryExcessPercent <= 0.5;
        boolean interior = interiorArgmax || plateauTolerance;
        boolean belowBaseline = finals[0] < finals[2] && finals[1] < finals[2];
        double saturationRate = total == 0 ? 0 : (double) saturated / total;
        boolean noSaturation = maxCap < 3 && saturationRate < 0.05;
        System.out.println("驗收標準：");
        System.out.println("1. 退化策略皆非 argmax：" + pass(degenerateNotArgmax));
        System.out.printf(Locale.ROOT,
                "2. argmax 為內點解或平台容差（平台 %.0f–%.0fM，內點最高 %.0fM → %.2f，"
                        + "邊界超出 %.3f%% ≤ 0.5%%）：%s%n",
                plateauMinBudget, plateauMaxBudget, bestInteriorBudget,
                bestInteriorPrice, boundaryExcessPercent, pass(interior));
        System.out.println("3. 休團與零投入期末股價低於基準 AI：" + pass(belowBaseline));
        System.out.printf(Locale.ROOT,
                "4. 無連續 ≥3 回合 rate 頂帽（max=%d）且 profitDev 飽和率 %.2f%% < 5%%：%s%n",
                maxCap, saturationRate * 100, pass(noSaturation));
        System.out.println();
    }

    private static void runSymmetricScan() {
        String[] names = {"全員基準 AI", "全員零投入最低品質", "全員固定 75M", "全員 All-in"};
        DecisionPolicy[] policies = {
                baselinePolicy(),
                (c, r, cash) -> GameConfig.clampDecision(c, cash, 0, 0.5, (r + c) % 4, 0),
                fixedBudgetPolicy(75),
                (c, r, cash) -> GameConfig.clampDecision(c, cash, cash, 1.5, (r + c) % 4, 0),
        };
        System.out.println("## 全員對稱策略對照（同質化閉式期望值）");
        System.out.println();
        System.out.println("| 策略 | 平均期末股價 |");
        System.out.println("|---|---:|");
        for (int s = 0; s < names.length; s++) {
            DecisionPolicy[] all = new DecisionPolicy[GameConfig.NUM_COMPANIES];
            Arrays.fill(all, policies[s]);
            ClosedFormResult res = closedFormGame(all);
            double avg = Arrays.stream(res.finalPrices()).average().orElse(0);
            System.out.printf(Locale.ROOT, "| %s | %.1f |%n", names[s], avg);
        }
        System.out.println();
    }

    private static String pass(boolean ok) {
        return ok ? "通過" : "未通過";
    }

    // ---------- AI 自對弈平衡掃描 ----------

    private static void runBalanceScan(int games, int cores) {
        int fans = 100_000;
        int n = GameConfig.NUM_COMPANIES;
        double[] priceSum = new double[n];
        double[] rankSum = new double[n];
        int[] wins = new int[n];
        try (SimulationEngine engine = new SimulationEngine(fans, cores)) {
            for (int game = 1; game <= games; game++) {
                MarketState state = new MarketState();
                state.beginRound();
                for (int round = 1; round <= GameConfig.TOTAL_ROUNDS; round++) {
                    MarketState.Snapshot snap = state.lockForSimulation();
                    SimulationEngine.Result res = engine.simulate(
                            game, round, snap.decisions(), snap.prevHeadShare(),
                            true, true, false);
                    state.applyResult(snap, res.revenues(), res.heads(), fans);
                    if (state.advanceAfterBroadcast()) {
                        break;
                    }
                }
                int[] ranking = state.ranking();
                double[] prices = state.prices();
                for (int rank = 0; rank < n; rank++) {
                    int company = ranking[rank];
                    rankSum[company] += rank + 1;
                    if (rank == 0) {
                        wins[company]++;
                    }
                }
                for (int i = 0; i < n; i++) {
                    priceSum[i] += prices[i];
                }
                if (game % 100 == 0) {
                    System.out.println("平衡掃描進度 " + game + "/" + games);
                }
            }
        }
        System.out.println("## AI 自對弈平衡掃描（" + games + " 局、" + fans + " 粉絲、含被動）");
        System.out.println();
        System.out.println("| 公司 | 平均最終股價 | 平均名次 | 奪冠勝率 |");
        System.out.println("|---|---:|---:|---:|");
        for (int i = 0; i < n; i++) {
            System.out.printf(Locale.ROOT, "| %s | %.1f | %.2f | %.1f%% |%n",
                    GameConfig.COMPANY_NAMES[i], priceSum[i] / games,
                    rankSum[i] / games, wins[i] * 100.0 / games);
        }
        System.out.println();
        System.out.println("輔助目標：奪冠勝率收斂於 9% ± 3%（1,000 局下標準誤約 0.9%）。");
    }
}
