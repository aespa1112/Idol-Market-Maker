package com.idolmarketmaker.server;

import com.idolmarketmaker.common.GameConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

/**
* 百萬級異質代理人蒙地卡羅模擬引擎（規格 §3.4／§7.1）。
*
* <p>確定性三流 RNG：輿情事件流（streamId=1001）、共同衝擊流（1002）、
* 16 個固定切片工作流（chunkId 0..15），種子皆由 {@link #seed} 衍生。
* 單執行緒與多執行緒共用同一 chunk 計算函數，主執行緒依 c=0..15 固定順序
* 循序歸約，保證同 JVM 內輸出 {@code Arrays.equals} 位元一致。</p>
*
* <p>粉絲池於建構時以 {@code FAN_POOL_SEED} 預生成：族群比例精確
* 20/50/30、消費額依族群均勻區間抽樣、確定性洗牌使各切片族群混合；
* 跨回合固定，粉絲具身份一致性。</p>
*/
public final class SimulationEngine implements AutoCloseable {

/** 固定切片數（單／多執行緒相同切法，為 bit-exact 前提）。 */
public static final int NUM_CHUNKS = 16;
public static final long STREAM_EVENT = 1001L;
public static final long STREAM_COMMON_SHOCK = 1002L;

// 種子衍生常數（§7.1 定案，勿改）
public static final long K1 = 0x9E3779B97F4A7C15L;
public static final long K2 = 0xBF58476D1CE4E5B9L;
public static final long K3 = 0x94D049BB133111EBL;

private static final RandomGeneratorFactory<RandomGenerator> RNG_FACTORY =
RandomGeneratorFactory.of("L64X128MixRandom");

private final int fanCount;
private final int cores;
private final ForkJoinPool pool;
private final byte[] fanGroup;
private final double[] fanSpend;

/**
* 單回合模擬結果。revenues 含全場平均掛鉤保底（v7.15，GameConfig.baseRevFor）；heads 為期望人數市占（人數）；
* newsShock 為各社當回合輿情衝擊 N_i（已套用加成與 clamp）；
* 無新聞事件時 newsTarget = -1、headline = ""、newsShock 全零。
*/
public record Result(double[] revenues, double[] heads, double[] newsShock,
int newsTarget, String headline, double exitRate) {
}

public SimulationEngine(int fanCount, int cores) {
if (fanCount <= 0) {
throw new IllegalArgumentException("fanCount must be positive: " + fanCount);
}
if (cores <= 0) {
throw new IllegalArgumentException("cores must be positive: " + cores);
}
this.fanCount = fanCount;
this.cores = cores;
this.pool = new ForkJoinPool(cores);
this.fanGroup = new byte[fanCount];
this.fanSpend = new double[fanCount];
buildFanPool();
}

public int fanCount() {
return fanCount;
}

public int cores() {
return cores;
}

@Override
public void close() {
pool.shutdown();
}

// =====================================================================
// 種子衍生（§7.1，public 供測試驗證）
// =====================================================================

/** 64-bit Stafford Mix13 雜湊。 */
public static long mix64(long z) {
z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
return z ^ (z >>> 31);
}

public static long seed(long gameId, long round, long streamId) {
return mix64(gameId * K1 ^ round * K2 ^ streamId * K3);
}

// =====================================================================
// 粉絲池預生成
// =====================================================================

private void buildFanPool() {
int n0 = (int) Math.round(fanCount * GameConfig.GROUP_SHARE[0]);
int n1 = (int) Math.round(fanCount * GameConfig.GROUP_SHARE[1]);
int n2 = fanCount - n0 - n1;
int[] counts = {n0, n1, n2};

RandomGenerator rng = RNG_FACTORY.create(GameConfig.FAN_POOL_SEED);
int idx = 0;
for (int g = 0; g < 3; g++) {
double min = GameConfig.GROUP_SPEND_MIN[g];
double range = GameConfig.GROUP_SPEND_MAX[g] - min;
for (int i = 0; i < counts[g]; i++) {
fanGroup[idx] = (byte) g;
fanSpend[idx] = min + range * rng.nextDouble();
idx++;
}
}
// 確定性 Fisher-Yates 洗牌（group 與 spend 同步交換），使切片族群混合
for (int i = fanCount - 1; i > 0; i--) {
int j = rng.nextInt(i + 1);
byte tmpGroup = fanGroup[i];
fanGroup[i] = fanGroup[j];
fanGroup[j] = tmpGroup;
double tmpSpend = fanSpend[i];
fanSpend[i] = fanSpend[j];
fanSpend[j] = tmpSpend;
}
}

// =====================================================================
// 模擬主入口
// =====================================================================

/**
* 執行一回合模擬。
*
* @param decisions 11 社生效決策（應經 GameConfig.clampDecision 裁剪）
* @param prevHeadShare 上回合期望人數市占 heads/N（首回合各 1/11；null 視為均勻）
* @param parallel true 用 ForkJoinPool 平行跑 16 切片，false 單執行緒循序
* @param eventsEnabled false 時新聞衝擊全零、共同衝擊 Z=0（且不抽 CJ 第二則）
* @param homogeneous true 時關閉被動加成（promo/quality/rev bonus、extra、
* loyaltyMin 歸零），供策略支配性掃描隔離預算效應
*/
public Result simulate(long gameId, int round, GameConfig.Decision[] decisions,
double[] prevHeadShare, boolean parallel,
boolean eventsEnabled, boolean homogeneous) {
validateInputs(decisions, prevHeadShare);
double[] prev = (prevHeadShare == null)
? uniformShare(): prevHeadShare;

// ---- 輿情事件流（1001）----
double[] newsShock = new double[GameConfig.NUM_COMPANIES];
int newsTarget = -1;
String headline = "";
if (eventsEnabled) {
RandomGenerator rngEvent =
RNG_FACTORY.create(seed(gameId, round, STREAM_EVENT));
newsTarget = rngEvent.nextInt(GameConfig.NUM_COMPANIES);
double shock1 = -1.1 + 2.2 * rngEvent.nextDouble();
double applied = shock1;
if (newsTarget == 5 && shock1 > 0) {
applied = shock1 * GameConfig.CJ_NEWS_MULT; // CJ 正面輿情加成
} else if (newsTarget == 2 && shock1 < 0) {
applied = shock1 * GameConfig.JYP_NEGATIVE_MULT; // JYP 負面輿情減半
}
newsShock[newsTarget] += applied;

boolean cjSecond = false;
if (decisions[5].ecoFlag()!= 1 && rngEvent.nextDouble() < GameConfig.CJ_SECOND_TOPIC_PROB) {
double shock2 = GameConfig.CJ_SECOND_SHOCK_MIN
+ (GameConfig.CJ_SECOND_SHOCK_MAX - GameConfig.CJ_SECOND_SHOCK_MIN) * rngEvent.nextDouble();
newsShock[5] += shock2 * GameConfig.CJ_NEWS_MULT;
cjSecond = true;
}
for (int i = 0; i < newsShock.length; i++) {
newsShock[i] = GameConfig.clamp(newsShock[i], -1.5, 1.5);
}
headline = buildHeadline(newsTarget, shock1, cjSecond);
}

// ---- 共同衝擊流（1002）----
double[] commonShock = new double[GameConfig.NUM_COMPANIES];
if (eventsEnabled) {
RandomGenerator rngCommon =
RNG_FACTORY.create(seed(gameId, round, STREAM_COMMON_SHOCK));
for (int i = 0; i < commonShock.length; i++) {
commonShock[i] = rngCommon.nextGaussian();
}
}

// ---- 迴圈外預計算 baseU[3][11]、sys[11]、indCoef[11]、revMult[11] ----
double[][] baseU = new double[3][GameConfig.NUM_COMPANIES];
double[] sys = new double[GameConfig.NUM_COMPANIES];
double[] indCoef = new double[GameConfig.NUM_COMPANIES];
double[] revMult = new double[GameConfig.NUM_COMPANIES];
double sqrtTerm = Math.sqrt(1.0 - GameConfig.ALPHA * GameConfig.ALPHA);
for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
GameConfig.Decision d = decisions[i];
double promo = homogeneous? 0.0: GameConfig.PROMO_BONUS[i];
double qualityBonus = homogeneous? 0.0: GameConfig.QUALITY_BONUS[i];
double effectiveBudget = d.budget() * (1.0 + promo);
double effectiveQuality = d.quality() * (1.0 + qualityBonus);
double loyaltyMin = homogeneous? 0.0: GameConfig.LOYALTY_MIN[i];
double loyalty = Math.max(loyaltyMin, GameConfig.clamp(
GameConfig.LOYALTY_GAIN * (prev[i] - 1.0 / GameConfig.NUM_COMPANIES),
GameConfig.LOYALTY_FLOOR, GameConfig.LOYALTY_CAP));
double logBudget = Math.log(1.0 + effectiveBudget);
for (int g = 0; g < 3; g++) {
double extra = homogeneous? 0.0: GameConfig.extraUtility(i, g);
baseU[g][i] = GameConfig.GROUP_WB[g] * logBudget
+ GameConfig.GROUP_WQ[g] * effectiveQuality
+ GameConfig.STRATEGY_UTILITY[d.strategyId()][g]
+ extra + loyalty + newsShock[i];
}
double sigma = GameConfig.SIGMA_BASE * GameConfig.VOL_MULT[i];
sys[i] = sigma * GameConfig.ALPHA * commonShock[i];
indCoef[i] = sigma * sqrtTerm;
// fanCount 是蒙地卡羅樣本規模而非市場規模：消費額以
// DEFAULT_NUM_FANS / fanCount 正規化，使 100k 平衡掃描與
// 5M 離線壓測和 1M 即時對戰維持同一經濟校準（規格 §3.1/§7.3）。
double spendScale = (double) GameConfig.DEFAULT_NUM_FANS / fanCount;
revMult[i] = spendScale * (1.0 + (homogeneous
? 0.0: GameConfig.revBonus(i, d.strategyId())));
}

// ---- 16 切片計算（單／多執行緒共用同一函數）----
double[][] chunkRevs = new double[NUM_CHUNKS][GameConfig.NUM_COMPANIES];
double[][] chunkHeads = new double[NUM_CHUNKS][GameConfig.NUM_COMPANIES];
if (parallel) {
List<Future<?>> futures = new ArrayList<>(NUM_CHUNKS);
for (int c = 0; c < NUM_CHUNKS; c++) {
final int chunkId = c;
futures.add(pool.submit(() -> computeChunk(
gameId, round, chunkId, baseU, sys, indCoef, revMult,
chunkRevs[chunkId], chunkHeads[chunkId])));
}
for (Future<?> future: futures) {
try {
future.get();
} catch (InterruptedException e) {
Thread.currentThread().interrupt();
throw new IllegalStateException("simulation interrupted", e);
} catch (ExecutionException e) {
throw new IllegalStateException("simulation chunk failed", e.getCause());
}
}
} else {
for (int c = 0; c < NUM_CHUNKS; c++) {
computeChunk(gameId, round, c, baseU, sys, indCoef, revMult,
chunkRevs[c], chunkHeads[c]);
}
}

// ---- 主執行緒循序歸約 c=0..15（嚴禁 parallel reduce）----
double[] revenues = new double[GameConfig.NUM_COMPANIES];
double[] heads = new double[GameConfig.NUM_COMPANIES];
for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
revenues[i] = GameConfig.baseRevFor(decisions); // v7.15 全場平均掛鉤保底
}
for (int c = 0; c < NUM_CHUNKS; c++) {
for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
revenues[i] += chunkRevs[c][i];
heads[i] += chunkHeads[c][i];
}
}
double totalHeads = 0.0;
for (double h: heads) {
totalHeads += h;
}
double exitRate = 1.0 - totalHeads / fanCount;
return new Result(revenues, heads, newsShock, newsTarget, headline, exitRate);
}

public Result simulateSingleThread(long gameId, int round,
GameConfig.Decision[] decisions,
double[] prevHeadShare,
boolean eventsEnabled, boolean homogeneous) {
return simulate(gameId, round, decisions, prevHeadShare,
false, eventsEnabled, homogeneous);
}

public Result simulateParallel(long gameId, int round,
GameConfig.Decision[] decisions,
double[] prevHeadShare,
boolean eventsEnabled, boolean homogeneous) {
return simulate(gameId, round, decisions, prevHeadShare,
true, eventsEnabled, homogeneous);
}

// =====================================================================
// 切片計算（熱迴圈）
// =====================================================================

private void computeChunk(long gameId, int round, int chunkId,
double[][] baseU, double[] sys, double[] indCoef,
double[] revMult, double[] outRevs, double[] outHeads) {
int start = (int) ((long) chunkId * fanCount / NUM_CHUNKS);
int end = (int) ((long) (chunkId + 1) * fanCount / NUM_CHUNKS);
RandomGenerator rng = RNG_FACTORY.create(seed(gameId, round, chunkId));
GaussianSource gaussian = new GaussianSource(rng);
double[] utilities = new double[GameConfig.NUM_COMPANIES];
double[] exps = new double[GameConfig.NUM_COMPANIES];
double tau = GameConfig.TAU;

for (int f = start; f < end; f++) {
int g = fanGroup[f];
double spend = fanSpend[f];
double[] base = baseU[g];
double outside = GameConfig.OUTSIDE_UTILITY[g];

double max = outside;
for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
double u = base[i] + sys[i] + indCoef[i] * gaussian.next();
utilities[i] = u;
if (u > max) {
max = u;
}
}
double denom = Math.exp((outside - max) / tau);
for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
double e = Math.exp((utilities[i] - max) / tau);
exps[i] = e;
denom += e;
}
double invDenom = 1.0 / denom;
for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
double p = exps[i] * invDenom;
outHeads[i] += p;
outRevs[i] += p * spend * revMult[i];
}
}
}

/**
* Box-Muller 高斯來源：每對均勻抽樣產生兩個標準常態，spare 快取於
* chunk 內跨粉絲沿用。chunk 專屬實例、抽樣順序固定，單／多執行緒
* 產生完全相同序列（bit-exact 前提）。
*/
private static final class GaussianSource {
private final RandomGenerator rng;
private double spare;
private boolean hasSpare;

GaussianSource(RandomGenerator rng) {
this.rng = rng;
}

double next() {
if (hasSpare) {
hasSpare = false;
return spare;
}
double u1;
do {
u1 = rng.nextDouble();
} while (u1 <= 0.0);
double u2 = rng.nextDouble();
double radius = Math.sqrt(-2.0 * Math.log(u1));
double theta = 2.0 * Math.PI * u2;
spare = radius * Math.sin(theta);
hasSpare = true;
return radius * Math.cos(theta);
}
}

// =====================================================================
// 輔助
// =====================================================================

// 新聞頭條庫（正/負 × 輕微/重大各 5 組）：索引由既有 shock 值衍生，
// 不新增 RNG 抽取，事件流序列與全部模擬數值逐值不變。
private static final String[][] HEADLINES = {
{"%s 新歌舞台直拍小幅出圈，粉絲熱度穩步升溫。",
 "%s 成員綜藝片段登上熱搜，路人好感度上升。",
 "%s 快閃活動口碑發酵，社群討論量增加。",
 "%s 新造型話題延燒，粉絲信心回暖。",
 "%s 幕後花絮釋出，核心粉絲黏著度提升。"},
{"%s 音源空降破表登頂，市場信心同步飆升！",
 "%s 世界巡演加場秒殺，海外粉絲熱度引爆！",
 "%s 新專輯首日銷量刷新紀錄，話題全面爆發！",
 "%s 國際頒獎典禮奪獎，品牌價值急升！",
 "%s 全員直拍破千萬觀看，粉絲經濟全面引燃！"},
{"%s 成員行程爭議引發討論，粉絲觀望中。",
 "%s 新歌評價兩極，社群熱度略為降溫。",
 "%s 活動延期消息傳出，市場信心小幅受挫。",
 "%s 造型爭議登上論壇，輿情略顯負面。",
 "%s 宣傳物料出包致歉，粉絲情緒受影響。"},
{"%s 爆發重大負面輿情，市場信心重挫！",
 "%s 舞台事故引發全網撻伐，粉絲大量流失！",
 "%s 合約爭議全面爆發，股價信心崩跌！",
 "%s 成員醜聞登上頭條，品牌形象嚴重受損！",
 "%s 演唱會取消引發退票潮，輿情失控！"}
};

private static String buildHeadline(int target, double shock, boolean cjSecond) {
String name = GameConfig.COMPANY_NAMES[target];
int category = shock >= 0 ? (shock >= 0.55 ? 1 : 0) : (shock <= -0.55 ? 3 : 2);
// shock 原為事件流均勻抽取 [-1.1,1.1]；以其小數擾動衍生索引，零新增抽取。
double u = (shock + 1.1) / 2.2;
double frac = (u * 997.0) % 1.0;
int idx = Math.min(4, Math.max(0, (int) (frac * 5)));
String headline = String.format(HEADLINES[category][idx], name);
if (cjSecond) {
headline += " CJ-Mnet ENM 專屬話題同步引爆！";
}
return headline;
}

private static double[] uniformShare() {
double[] share = new double[GameConfig.NUM_COMPANIES];
for (int i = 0; i < share.length; i++) {
share[i] = 1.0 / GameConfig.NUM_COMPANIES;
}
return share;
}

private static void validateInputs(GameConfig.Decision[] decisions,
double[] prevHeadShare) {
if (decisions == null || decisions.length!= GameConfig.NUM_COMPANIES) {
throw new IllegalArgumentException("decisions length must be 11");
}
for (int i = 0; i < decisions.length; i++) {
GameConfig.Decision d = decisions[i];
if (d == null) {
throw new IllegalArgumentException("decisions[" + i + "] must not be null");
}
if (!Double.isFinite(d.budget()) ||!Double.isFinite(d.quality())
|| d.budget() < 0.0 || d.quality() < 0.0) {
throw new IllegalArgumentException(
"decisions[" + i + "] budget/quality must be finite and >= 0");
}
if (d.strategyId() < 0 || d.strategyId() >= GameConfig.STRATEGY_NAMES.length) {
throw new IllegalArgumentException(
"decisions[" + i + "] strategyId out of range: " + d.strategyId());
}
if (d.ecoFlag()!= 0 && d.ecoFlag()!= 1) {
throw new IllegalArgumentException(
"decisions[" + i + "] ecoFlag must be 0 or 1: " + d.ecoFlag());
}
}
if (prevHeadShare!= null) {
if (prevHeadShare.length!= GameConfig.NUM_COMPANIES) {
throw new IllegalArgumentException("prevHeadShare length must be 11");
}
for (double v: prevHeadShare) {
if (!Double.isFinite(v)) {
throw new IllegalArgumentException("prevHeadShare must be finite");
}
}
}
}
}
