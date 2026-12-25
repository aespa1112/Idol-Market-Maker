package com.idolmarketmaker.common;

/**
 * 全域遊戲參數與 11 家公司／4 種策略的特性係數（規格 §3）。
 * 所有金錢單位統一為百萬美元（M）。純常數與純函數，無狀態。
 */
public final class GameConfig {

    private GameConfig() {
    }

    // ---- 基本規模與時序 ----
    public static final int NUM_COMPANIES = 11;
    public static final int TOTAL_ROUNDS = 12;
    public static final int DECISION_WINDOW_MS = 12000;
    public static final int GAME_OVER_DELAY_MS = 30000;
    public static final double INITIAL_CASH = 100.0;
    public static final double INITIAL_PRICE = 100.0;
    public static final double BASE_REV = 8.0;
    /** 保底全場平均投入門檻（M，v7.15 全場平均掛鉤）：平均投入達此值保底全額。 */
    public static final double BASE_REV_FIELD_THRESHOLD = 30.0;
    /** 保底下限比例（v7.15）：全場怠惰時保底 = BASE_REV × 此比例 = 2.0M。 */
    public static final double BASE_REV_FLOOR_RATIO = 0.25;
    public static final double ECO_OPEX = 8.0;
    public static final int DEFAULT_NUM_FANS = 1_000_000;
    public static final long FAN_POOL_SEED = 20261216L;

    // ---- 網路 ----
    public static final int DEFAULT_PORT = 8888;
    public static final int HEARTBEAT_MS = 15000;
    public static final int SERVER_SO_TIMEOUT_MS = 45000;
    public static final int CLIENT_SO_TIMEOUT_MS = 60000;

    // ---- 效用模型參數（§3.4）----
    public static final double SIGMA_BASE = 0.75;
    public static final double ALPHA = 0.40;
    public static final double TAU = 1.0;

    /** 消費外部選項保留效用 u^out[g]，g = 0 死忠、1 路人、2 海外。 */
    public static final double[] OUTSIDE_UTILITY = {5.266, 6.763, 5.972};

    // ---- 11 家公司（§3.2，索引即 companyId）----
    public static final String[] COMPANY_NAMES = {
            "HYBE-X Capital",       // 0
            "SM-Lab Studio",        // 1
            "JYP-Star Nation",      // 2
            "YG-Black Vault",       // 3
            "Kakao-Melon Ent.",     // 4
            "CJ-Mnet ENM",          // 5
            "CUBE-CubeX Ent.",      // 6
            "FNC-BandLive Ent.",    // 7
            "Blitzway Studios",     // 8
            "RBW-VocalHaus Ent.",   // 9
            "Fantagio-VisualStar"   // 10
    };

    /** 宣傳預算轉化加成：HYBE +0.13（v7.14 平衡校準，v7.13 為 +0.15）。 */
    public static final double[] PROMO_BONUS =
            {0.13, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};

    /** 製作水準加成：SM +0.08。 */
    public static final double[] QUALITY_BONUS =
            {0.0, 0.08, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};

    /**
     * 營收加成：YG +0.06、Kakao +0.14、CUBE +0.06（自給創作邊際）、
     * FNC +0.12、Blitzway +0.14（v7.14 平衡校準）。
     */
    public static final double[] REV_BONUS =
            {0.0, 0.0, 0.0, 0.06, 0.14, 0.0, 0.06, 0.12, 0.14, 0.0, 0.0};

    /** 製作費率：CUBE 0.35（減免 65%，v7.14 平衡校準，v7.13 為 0.75），其餘 1.0。 */
    public static final double[] COST_RATE =
            {1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 0.35, 1.0, 1.0, 1.0, 1.0};

    /** 社群波動倍率：YG 1.15（v7.14 平衡校準，v7.13 為 1.4），其餘 1.0。 */
    public static final double[] VOL_MULT =
            {1.0, 1.0, 1.0, 1.15, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0};

    /** 忠誠樓板 Lmin：JYP 0.14、RBW 0.15（v7.14 平衡校準），其餘 0。 */
    public static final double[] LOYALTY_MIN =
            {0.0, 0.0, 0.14, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.15, 0.0};

    // ---- 輿情被動常數（§3.2，v7.14 平衡校準）----
    /** CJ-Mnet 正面輿情加成倍率（v7.13 為 1.35）。 */
    public static final double CJ_NEWS_MULT = 1.20;
    /** CJ-Mnet 每回合第二則正面話題觸發機率（v7.13 為 0.25）。 */
    public static final double CJ_SECOND_TOPIC_PROB = 0.20;
    /** CJ-Mnet 第二則話題原始衝擊下限（v7.13 為 0.50）。 */
    public static final double CJ_SECOND_SHOCK_MIN = 0.20;
    /** CJ-Mnet 第二則話題原始衝擊上限（v7.13 為 1.10）。 */
    public static final double CJ_SECOND_SHOCK_MAX = 0.60;
    /** JYP-Star 負面輿情減半倍率（不變）。 */
    public static final double JYP_NEGATIVE_MULT = 0.50;

    // ---- 4 種回歸策略（§3.3）----
    public static final String[] STRATEGY_NAMES = {
            "全面均衡回歸",   // 0
            "數位音源主打",   // 1
            "全球世巡衝刺",   // 2
            "實體簽售特典"    // 3
    };

    /** STRATEGY_UTILITY[strategyId][group] 受眾效用加成。 */
    public static final double[][] STRATEGY_UTILITY = {
            {0.00, 0.00, 0.00},
            {-0.10, 0.35, 0.05},
            {0.00, -0.10, 0.45},
            {0.40, -0.05, -0.10}
    };

    /** 策略品質費倍率。 */
    public static final double[] STRAT_COST_MULT = {1.0, 0.8, 1.35, 1.1};

    // ---- 粉絲族群（§3.4(1)）----
    public static final double[] GROUP_SHARE = {0.2, 0.5, 0.3};
    /** 預算權重 wb[g]（v7.13 校準：v7.12 值 ×0.97）。 */
    public static final double[] GROUP_WB = {0.776, 1.455, 1.164};

    // ---- v7.13 校準常數（2026-12-17，方案一b）----
    /** 忠誠慣性增益：L = clamp(LOYALTY_GAIN × (prevShare − 1/11), LOYALTY_FLOOR, LOYALTY_CAP)。 */
    public static final double LOYALTY_GAIN = 1.25;
    /** 忠誠慣性下限（不變）。 */
    public static final double LOYALTY_FLOOR = -0.15;
    /** 忠誠慣性上限（v7.12 為 +0.20，校準下修）。 */
    public static final double LOYALTY_CAP = 0.08;
    /** 股價 rate 公式 cashScore 係數（v7.12 為 0.08，校準下修）。 */
    public static final double RATE_CASH_COEF = 0.04;
    /** 品質權重 wq[g]。 */
    public static final double[] GROUP_WQ = {1.6, 0.9, 1.1};
    /** 單人消費均勻區間下限（M）。 */
    public static final double[] GROUP_SPEND_MIN = {0.00036, 0.00012, 0.00036};
    /** 單人消費均勻區間上限（M）。 */
    public static final double[] GROUP_SPEND_MAX = {0.00072, 0.00036, 0.00072};

    /**
     * 一回合決策（生效值）。ecoFlag = 1 表示主動休團或強制財務重整，
     * 此時 budget = quality = 0，實際成本由 {@link #costFor} 另行計算。
     */
    public record Decision(double budget, double quality, int strategyId, int ecoFlag) {
    }

    public static double clamp(double v, double lo, double hi) {
        if (v < lo) {
            return lo;
        }
        if (v > hi) {
            return hi;
        }
        return v;
    }

    /** 營收加成（含 FNC 搭配世巡策略的額外 +0.06）。 */
    public static double revBonus(int company, int strategy) {
        checkCompany(company);
        checkStrategy(strategy);
        double bonus = REV_BONUS[company];
        if (company == 7 && strategy == 2) {
            bonus += 0.06;
        }
        return bonus;
    }

    /** 族群專屬額外效用：Fantagio 對大眾路人粉（group = 1）+0.42（v7.14 平衡校準，v7.13 為 +0.35）。 */
    public static double extraUtility(int company, int group) {
        checkCompany(company);
        if (group < 0 || group > 2) {
            throw new IllegalArgumentException("group out of range: " + group);
        }
        return (company == 10 && group == 1) ? 0.42 : 0.0;
    }

    /** 品質製作費 = quality * 2.5 * costRate * stratCostMult。 */
    public static double qualityCost(int company, double quality, int strategy) {
        checkCompany(company);
        checkStrategy(strategy);
        return quality * 2.5 * COST_RATE[company] * STRAT_COST_MULT[strategy];
    }

    /**
     * 資金防呆裁剪（§3.1／§5.2），回傳最終生效決策：
     * <ul>
     *   <li>eco = 1（主動休團）或 cash &lt; 5（強制財務重整）→ (0, 0, strategy, 1)；</li>
     *   <li>quality 先 clamp 至 [0.5, 3.0] 得 qualityClamped，budget 下限 0；</li>
     *   <li>原始總成本 budget + qualityCost(qualityClamped) 超過 cash 時，
     *       先保留 qualityClamped 下修 budget = cash - qualityCost；
     *       若品質費本身已超過 cash，則 budget = 0 並等比例下調
     *       qualityEffective = cash / (2.5 * costRate * stratCostMult)。</li>
     * </ul>
     */
    public static Decision clampDecision(int company, double cash, double budget,
                                         double quality, int strategy, int eco) {
        checkCompany(company);
        checkStrategy(strategy);
        if (eco != 0 && eco != 1) {
            throw new IllegalArgumentException("ecoFlag must be 0 or 1: " + eco);
        }
        if (!Double.isFinite(cash) || !Double.isFinite(budget) || !Double.isFinite(quality)) {
            throw new IllegalArgumentException("cash/budget/quality must be finite");
        }
        if (eco == 1 || cash < 5.0) {
            return new Decision(0.0, 0.0, strategy, 1);
        }
        double qualityClamped = clamp(quality, 0.5, 3.0);
        double effectiveBudget = Math.max(0.0, budget);
        double qCost = qualityCost(company, qualityClamped, strategy);
        if (effectiveBudget + qCost > cash) {
            if (qCost > cash) {
                double qualityEffective =
                        cash / (2.5 * COST_RATE[company] * STRAT_COST_MULT[strategy]);
                return new Decision(0.0, qualityEffective, strategy, 0);
            }
            effectiveBudget = cash - qCost;
        }
        return new Decision(effectiveBudget, qualityClamped, strategy, 0);
    }

    /**
     * 總成本分段函數（§3.4(2)，判定優先序：強制重整 &gt; 主動休團 &gt; 正常回歸）。
     * 傳入的 Decision 應為 {@link #clampDecision} 的生效值。
     */
    public static double costFor(int company, double cash, Decision d) {
        checkCompany(company);
        if (d == null) {
            throw new IllegalArgumentException("decision must not be null");
        }
        if (cash < 5.0) {
            return Math.max(0.0, Math.min(ECO_OPEX, 0.5 * cash));
        }
        if (d.ecoFlag() == 1) {
            return ECO_OPEX;
        }
        double raw = d.budget() + qualityCost(company, d.quality(), d.strategyId());
        return Math.min(cash, Math.max(ECO_OPEX, raw));
    }

    /**
     * 近似 Nash 均衡基準 AI（§3.1）：budget = min(37, 0.45*cash)、quality = 1.5、
     * strategy = (round + company) % 4；cash &lt; 5 時進入重整（eco）。
     * 結果再經 {@link #clampDecision} 裁剪。
     */
    public static Decision aiDecision(int company, int round, double cash) {
        checkCompany(company);
        int strategy = Math.floorMod(round + company, 4);
        if (cash < 5.0) {
            return new Decision(0.0, 0.0, strategy, 1);
        }
        double budget = Math.min(37.0, 0.45 * cash);
        return clampDecision(company, cash, budget, 1.5, strategy, 0);
    }

    // 特性化 AI 偏好（v7.17 選配 --ai=varied；預設基準 AI 不變）：
    // 偏好策略、預算倍率、品質偏移，依各社被動設計。
    private static final int[] VARIED_STRATEGY = {0, 1, 3, 2, 1, 1, 0, 2, 0, 3, 1};
    private static final double[] VARIED_BUDGET_MULT =
            {1.25, 0.9, 0.85, 1.1, 1.0, 1.05, 0.8, 1.0, 0.95, 0.85, 1.0};
    private static final double[] VARIED_QUALITY_ADD =
            {0.0, 0.4, 0.1, 0.3, 0.0, 0.0, 0.5, 0.0, 0.2, 0.3, -0.1};

    /**
     * 特性化 AI（選配模式）：依公司被動偏好出牌（如 FNC 偏世巡、
     * Fantagio 偏數位主打、CUBE 以製作費減免拉高品質）。
     * 僅伺服器以 --ai=varied 啟動時使用；預設基準 AI 校準不受影響。
     */
    public static Decision variedAiDecision(int company, int round, double cash) {
        checkCompany(company);
        int strategy = VARIED_STRATEGY[company];
        if (cash < 5.0) {
            return new Decision(0.0, 0.0, strategy, 1);
        }
        double budget = Math.min(37.0 * VARIED_BUDGET_MULT[company],
                0.45 * cash * VARIED_BUDGET_MULT[company]);
        double quality = Math.max(0.5, 1.5 + VARIED_QUALITY_ADD[company]);
        return clampDecision(company, cash, budget, quality, strategy, 0);
    }

    /**
     * 單席名目投入（v7.15 保底掛鉤定義）：budget + quality × 2.5 × stratCostMult，
     * 不乘 costRate（名目品質費）；eco（休團／強制重整）投入為 0。
     * 傳入應為 {@link #clampDecision} 的生效值。
     */
    public static double investOf(Decision d) {
        if (d == null) {
            throw new IllegalArgumentException("decision must not be null");
        }
        checkStrategy(d.strategyId());
        if (d.ecoFlag() == 1) {
            return 0.0;
        }
        return d.budget() + d.quality() * 2.5 * STRAT_COST_MULT[d.strategyId()];
    }

    /**
     * 每回合保底（v7.15 方案 B 全場平均掛鉤，§3.1）：
     * base = BASE_REV × clamp(全場平均投入 / BASE_REV_FIELD_THRESHOLD,
     * BASE_REV_FLOOR_RATIO, 1.0)，全場 11 席同一值，休團席同樣領取。
     * 單一偏離者拉不動平均（10 席基準 AI 時休團席仍領全額），
     * 全場集體怠惰時保底降至下限 2.0M，消除對稱集體怠惰最優。
     */
    public static double baseRevFor(Decision[] decisions) {
        if (decisions == null || decisions.length != NUM_COMPANIES) {
            throw new IllegalArgumentException(
                    "decisions must have " + NUM_COMPANIES + " entries");
        }
        double meanInvest = 0.0;
        for (Decision d : decisions) {
            meanInvest += investOf(d) / NUM_COMPANIES;
        }
        return BASE_REV * clamp(meanInvest / BASE_REV_FIELD_THRESHOLD,
                BASE_REV_FLOOR_RATIO, 1.0);
    }

    private static void checkCompany(int company) {
        if (company < 0 || company >= NUM_COMPANIES) {
            throw new IllegalArgumentException("companyId out of range: " + company);
        }
    }

    private static void checkStrategy(int strategy) {
        if (strategy < 0 || strategy >= STRATEGY_NAMES.length) {
            throw new IllegalArgumentException("strategyId out of range: " + strategy);
        }
    }
}
