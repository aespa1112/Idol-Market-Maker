# 《造星操盤手：Idol Market Maker》多人連線娛樂資本模擬戰情室
**Java 視窗與網路程式設計 — 期末專題企劃書（v7.17 改進清單三階段版，2026-12-25）**

> **學術教學免責聲明**：本專題為大學資訊工程學系「視窗與網路程式設計」課程教學與系統架構展示用途。遊戲內所有企業代號、特性數值、股價波動與突發新聞事件均為純屬虛構之數學模擬設定，與現實世界任何娛樂公司之實際營運狀況無關。

---

## 一、 專題背景與開發動機

在現代 K-POP 娛樂產業中，各大經紀公司不僅在音樂製作與藝人養成上競爭，更在回歸（Comeback）檔期安排、受眾分層行銷與資本市場股價表現上展開全方位博弈。同時，全球數百萬名粉絲的消費行為因「死忠核心粉」、「大眾路人粉」與「海外串流粉」的偏好差異，以及跨回合作品口碑累積，呈現高度非線性與路徑依賴（Path Dependence）特性。

本專題開發一款 Java 架構（JDK 17+；server／common／測試零第三方依賴，client GUI 使用 JavaFX 21）的多人即時連線策略模擬遊戲——**《造星操盤手：Idol Market Maker》**，整合以下三項核心技術：
1. **網路通訊（TCP Socket + Length-Prefixed Framing）**：採用權威伺服器（Authoritative Server）架構、自訂長度前綴二進位協定、獨立連線寫出佇列（防 Head-of-Line Blocking）、雙向心跳保活與斷線 AI 無縫接管機制，支援最多 11 名玩家同場操盤。
2. **多執行緒平行運算（可控 `ForkJoinPool` + 確定性三流 RNG）**：伺服器端建構百萬級異質代理人蒙地卡羅模擬引擎，透過固定切片種子與三條獨立隨機數流（事件流、共同衝擊流、區塊工作流），在確保同一 JVM 內單執行緒與多執行緒輸出位元嚴格一致（`Arrays.equals` Bit-Exact）的前提下，平行計算 100 萬名粉絲的市場分配與人數市占歸約。
3. **視覺化戰情室介面（JavaFX 21 `Canvas` + CSS）**：建構深色金融終端機風格的雙畫面 GUI，即時繪製 11 家公司股價波動曲線、動態排序 `TableView` 財報排行榜與突發新聞跑馬燈。

---

## 二、 系統整體架構與生命週期設計

### 1. Client-Server 三層模組化架構

```text
┌──────────────────────────────────────────────────────────────────────────┐
│                     Client 端 (JavaFX GUI，最多 11 開)                      │
│  [FX Application Thread] 繪製走勢圖、動態排行榜、處理滑桿與聊天輸入       │
│  [Network 監聽執行緒] 依 [length][id][payload] 幀格式讀取並 runLater       │
│  [Heartbeat 排程器] 每 15 秒發送雙向 PKT_HEARTBEAT 維持大廳與休賽連線活性   │
└────────────────────────────────────┬─────────────────────────────────────┘
                                     │ TCP Socket (Length-Prefixed 二進位幀)
┌────────────────────────────────────▼─────────────────────────────────────┐
│                     Server 端 (無 GUI 權威市場伺服器)                       │
│  1. [Main Accept 執行緒] 監聽 Port 8888，建未加入 session 並送席次狀態    │
│  2. [Session Reader 執行緒池] 阻塞讀取單一玩家封包（SoTimeout = 45,000ms） │
│  3. [Session Writer 執行緒] 每連線獨立有界佇列 (64 幀) 非阻塞寫出，防阻塞   │
│  4. [單發排程器 Single-Shot Scheduler] 驅動四階段狀態機自我鏈接推進回合     │
│  5. [自建 ForkJoinPool(cores)] 固定 16 切片執行無鎖平行蒙地卡羅模擬         │
└──────────────────────────────────────────────────────────────────────────┘
```

* **Client 端心跳執行緒規範**：`NetworkClient` 收到伺服器回傳的 `PKT_HEARTBEAT` 時，**直接於網路監聽執行緒處理並重置讀取狀態／維持 `SoTimeout` 活性**，**不經由 `Platform.runLater`**，避免 FX 執行緒繪圖忙碌時延遲處理導致誤判逾時。
* **Server 端優雅關閉（Graceful Shutdown）**：主控台支援輸入 `shutdown` 指令。執行時依序：(1) 停止排程器接受新回合；(2) 向所有在線連線廣播 `PKT_ERROR(ERR_SERVER_SHUTDOWN)`；(3) 等待寫出佇列短暫排空後關閉所有 `Socket`；(4) 呼叫 `ForkJoinPool.shutdown()` 與 `ExecutorService.shutdownNow()` 釋放執行緒資源。

### 2. 專案目錄結構規劃
* `com.idolmarketmaker.common`：`Protocol.java`（15 種封包常數、`PKT_ERROR` 錯誤碼常數、定義 `PROTOCOL_VERSION = 1` 常數與幀讀寫工具）、`GameConfig.java`（全域參數、`OUTSIDE_UTILITY[3]` 與 11 社特性係數）。
* `com.idolmarketmaker.server`：`MarketServer.java`（Socket 連線、有界寫出佇列、回合排程與主控台指令處理）、`MarketState.java`（四階段狀態機、原子搶位與帳務結算）、`SimulationEngine.java`（預生成粉絲池、迴圈外提最佳化與單／多執行緒雙引擎）、`BenchmarkRunner.java`（離線效能基準測試、策略支配性掃描與 1,000 局平衡性掃描工具）。
* `com.idolmarketmaker.client`：`WarRoomApp.java`（JavaFX 主視窗與雙畫面切換）、`NetworkClient.java`（背景網路收發與雙向心跳發送，UI 派送器注入、不依賴 UI toolkit）、`PriceChartView.java`（Canvas 焦點凸顯走勢圖）、`warroom.css`（深色主題）。

### 3. 四階段回合狀態機與決策優先序
為避免「模擬到一半玩家修改預算」導致資料不一致，伺服器維護嚴格的單回合相位狀態機（使用單發 `schedule()` 自我鏈接，確保結算時間不擠壓下一回合決策倒數）：

```text
  ┌──────────────┐  倒數結束   ┌──────────────┐  短鎖快照   ┌──────────────┐
  │   DECIDING   │ ─────────▶ │    LOCKED    │ ─────────▶ │  SIMULATING  │
  │ (開放提交決策)│            │ (拒絕修改本季)│            │ (鎖外平行計算)│
  └──────────────┘            └──────────────┘            └──────────────┘
         ▲                                                        │
         │ 30秒休賽後新局(gameId++)                                ▼ 短鎖寫回
  ┌──────────────┐  Round>=12  ┌──────────────┐  廣播完成   ┌──────────────┐
  │  LOBBY_WAIT  │ ◀───────── │  GAME_OVER   │ ◀───────── │  BROADCAST   │
  └──────────────┘            └──────────────┘            └──────────────┘
```

（若 `Round < 12` 發生 `ERR_SIMULATION_FAILED`，重置回 `DECIDING` 且 `Round` 遞增 `1`，並廣播 `PKT_ROUND_START` 通知新回合開始；若失敗發生於 `Round 12`，跳過 `SIMULATING` 直接進入 `GAME_OVER` 且不廣播 `PKT_ROUND_START`，詳見下方結算失敗復原機制第 (c) 點；完整異常分支流程另見 §4.1 Mermaid 流程圖。）

* **決策生效優先序（Last-Write-Wins）**：在 `LOCKED` 與 `SIMULATING` 期間抵達的決策不會被丟棄，而是寫入 `nextRoundBuffer` 並回傳 `PKT_DECISION_ACK(queuedForNext=true)`；當下一回合 `DECIDING` 開始時，系統先將 `nextRoundBuffer` 合併為預設值，之後該回合內任何新提交皆直接覆蓋之。優先序為：
$$\text{本回合 DECIDING 最新提交} > \text{nextRoundBuffer（上回合鎖定期排入）} > \text{沿用上一回合數值}$$
* **結算失敗復原機制**：
  * (a) `SimulationEngine.simulate()` 以 `try-catch` 包裹，並以 `Future.get(10, TimeUnit.SECONDS)` 控管逾時。
  * (b) 若拋出任何例外或逾時，立即取消該次任務，並廣播 `PKT_ERROR(ERR_SIMULATION_FAILED)` 給所有在線玩家。
  * (c) 狀態機強制重置回 `DECIDING`，且 `Round` 遞增 `1`（視為該回合已跳過），**不重試**。若 `Round < 12`，重置回 `DECIDING` 後伺服器廣播 `PKT_ROUND_START` 通知新回合開始；若失敗發生於 Round 12，`Round` 遞增後為 `13`，視為賽季結束，直接進入 `GAME_OVER` 階段（不進行 Round 13 決策），且不廣播 `PKT_ROUND_START`。
  * (d) 各公司現金、股價與累計總營收 `cumRev` 均維持結算前快照不變（該回合無結算）。
  * (e) 玩家可重新提交下一回合決策，確保伺服器不卡死於 `SIMULATING`。
* **賽季結束與開新局生命週期**：第 12 回合結算完畢後廣播 `PKT_GAME_OVER`（含 12 回合累計總營收 `cumulativeRevenues`；平手判定順序：1. 最終股價 $\rightarrow$ 2. 期末帳上現金 $\rightarrow$ 3. 12 回合累計總營收 $\rightarrow$ 4. `companyId` 升序，以確保 `rankedCompanyIds` 具完全確定性）。倒數 30 秒展示榜單後，伺服器自動重開新賽季（`gameId++`、所有真人玩家 TCP 連線保留，但 11 格席次全數清空、`seatType` 歸 `0`、**`hostCompanyId = -1`（無房主）**、廣播 `PKT_LOBBY_STATE`）。客戶端收到 `PKT_LOBBY_STATE` 後自動切回大廳畫面，玩家須重新發送 `PKT_JOIN` 選擇公司；**第一個成功加入者成為新房主（`isHost = true`）**，伺服器隨即廣播新的 `PKT_LOBBY_STATE`。本系統不採用「自動保留原席次」設計，避免玩家在 `GAME_OVER` 展示期間暫離或未注意而於新局無意間自動延續舊決策。亦支援伺服器主控台輸入 `reset` 指令立即重開。
* **斷線、房主移交與玩家重連處理**：玩家斷線（含 `SoTimeout` 逾時或異常關閉）後，席次立即標記為 `seatType = 2`（AI 接管）並廣播 `PKT_PLAYER_LEFT`。若斷線者非房主，`newHostId` 維持當前房主 ID 不變；若斷線者為房主，則依 `companyId` 升序移交予下一位在線真人玩家（若場上已無其他真人玩家，則 `newHostId = -1`）。原玩家若重新連線，**一律視為新玩家**，須重新發送 `PKT_JOIN` 搶佔空位（`seatType = 0`）或 AI 託管席次（`seatType = 2`），不支援自動恢復原席次與斷線前未結算之決策。

---

## 三、 遊戲核心機制與數值平衡模型

### 1. 全系統統一貨幣單位與經濟循環平衡設計
* **貨幣單位統一規範**：全系統所有金錢變數（初始現金、宣傳預算、製作費用、單人消費額、商業保底與累計營收）內部與公式推導**一律統一為「百萬美元（$\text{M}$）」**。
* **賽季規模與潛在／實際產業總盤**：每局共 **12 回合**（每回合決策窗口 `12,000 ms`）。支援 1～11 名真人玩家連線，未滿 11 人時由規則式 AI 自動補齊。各公司初始現金 $\text{INITIAL\_CASH} = 100.0\text{M}$、初始股價 $= 100.0$。每回合模擬 $1,000,000$ 名全球粉絲，單人年度綜合消費加權平均為 $0.00039\text{M}$，故**潛在消費池**為 $390.0\text{M}$。導入 §3.4(2) 的消費外部選項（基準態退出率約 $8\%$）後，基準態**實際分配消費額**為 $390.0 \times (1 - 0.08) \approx 358.8\text{M}$，加上每家商業授權與基本盤保底（v7.15 全場平均掛鉤，基準態全場平均投入約 $41\text{M}$ 超過門檻 $30\text{M}$，保底全額 $\text{BASE\_REV} = 8.0\text{M}$，全產業 $88.0\text{M}$），未計入各社營收加成前之單回合產業總營收約為 $446.8\text{M}$。
* **兩組基準態經濟數字對照（不可混用）**：
  * **(a) 同質化掃描對照組（關閉所有被動加成）**：用於隔離預算效應，基準 AI（`budget = 37.0M`, `quality = 1.5`）單回合淨利約為 $-0.14\text{M}$，屬刻意校準之中性基準。
  * **(b) 實際 11 社含被動對戰組（平均 `revBonus` 約 $+8\%$）**：基準 AI 單回合淨利預期為正、帳上現金緩步成長；確切均值與穩態現金需待 `BenchmarkRunner` 實測填寫。
* **近似 Nash 均衡基準 AI 策略**：為防止固定比例預算淪為可被輕易剝削的被動標靶，AI 席次採用近似對稱最佳回應策略：投入預算 $\text{budget} = \min(37.0,\ 0.45 \times \text{cash})$、製作水準 $\text{quality} = 1.5$、策略輪替 `strategyId = (round + companyId) % 4`。
* **保底全場平均掛鉤（v7.15 方案 B，2026-12-17）**：每回合保底不再無條件發放，改為與全場投入熱度掛鉤：
$$\text{base} = \text{BASE\_REV} \times \text{clamp}\left(\frac{\overline{\text{invest}}}{30},\ 0.25,\ 1.0\right), \qquad \text{invest}_i = \text{budget}_i + \text{quality}_i \times 2.5 \times \text{stratCostMult}_{s_i}$$
  其中 $\overline{\text{invest}}$ 為 11 席名目投入（生效決策值；品質費不乘 `costRate`；休團／強制重整席投入為 0）之平均，門檻 `BASE_REV_FIELD_THRESHOLD = 30.0`、下限比例 `BASE_REV_FLOOR_RATIO = 0.25`（常數集中於 `GameConfig`，計算函數 `GameConfig.baseRevFor`）。保底全場 11 席同一值，**休團席同樣領取**：場熱（平均投入 ≥ 30M，如 10 席基準 AI＋1 席休團時平均約 37.3M）領全額 8.0M，戰術休團代價不變；全場集體怠惰（平均投入 ≤ 7.5M）保底降至下限 2.0M。設計理由：v7.14 全員對稱對照顯示集體零投入（106.0）優於全員基準 AI（98.5），根源是無條件保底；全場平均掛鉤使單一偏離者拉不動平均（支配性掃描逐值不變），僅在全場一起擺爛時收回保底，對稱零投入降至 85.8（見 §7.3 第 4 項）。自身投入掛鉤與市占掛鉤經量化對照否決（前者重稅休團並使落後者死亡螺旋，後者形成雪球）。**殘留揭露**：全員中等投入（如全員預算 10M）對稱股價仍高於全員基準，屬集體最適低於個人最適的囚徒困境結構；排名制下個人誘因方向正確（他人零投入時偏離投入者大幅領先，零投入非 Nash 均衡），不另行處理。
* **營運成本地板、主動休團與強制財務重整機制**：
  * 玩家投入預算滑桿範圍 $\text{budget} \in [0,\ \text{cash}]$、製作水準滑桿範圍 $\text{quality} \in [0.5,\ 3.0]$（步進 `0.1`）。若因前季虧損導致延續決策總成本超過現有現金，伺服器依序執行：**先保留 $\text{quality}_{\text{clamped}}$（clamp 至 `3.0` 後的初始值）並下修 `budget`；若仍不足支付品質費，則等比例下調 $\text{quality}_{\text{clamped}}$ 得到 $\text{quality}_{\text{effective}}$ 至可負擔上限**。（註：若未發生超支，則 $\text{quality}_{\text{effective}} = \text{quality}_{\text{clamped}}$；若原始 `quality` 超過 `3.0`，應先依 §5.2 clamp 至 `3.0` 得到 $\text{quality}_{\text{clamped}}$，再計算原始總成本與裁剪。）
  * **正常回歸成本地板**：正常回歸回合的總成本一律不得低於 $\text{ECO\_OPEX} = 8.0\text{M}$（`cash < 8.0` 時以現有現金為上限），防止玩家透過微額投入（如 `budget=0, quality=0.5, strategy=1` 僅付 `1.0M`）規避休團維持費並白領基本盤保底。
  * **主動休團（`ecoFlag = 1`）**：強制 `budget = 0`、`quality = 0`，但仍須支付基本人事與合約維持費 $\text{ECO\_OPEX} = 8.0\text{M}$（`cost = 8.0M`），確保「無腦每回合休團」無法勝過積極經營。
  * **強制財務重整（$\text{cash} < 5.0\text{M}$）**：自動進入重整狀態（`budget = 0`、`quality = 0`），營運費減免為 $\text{cost} = \min(8.0,\ 0.5 \cdot \text{cash})$，領取保底（場熱時全額 $8.0\text{M}$，v7.15 全場平均掛鉤）後單回合即可回血脫離破產區間。

> **v7.12 修訂說明（M1）**：於 §3.1 營運成本與資金防呆裁剪段落引入 $\text{quality}_{\text{effective}}$，明確區分「clamp 至 `3.0` 後的初始值 $\text{quality}_{\text{clamped}}$」與「資金防呆裁剪後的最終生效值 $\text{quality}_{\text{effective}}$」。

### 2. 韓國 11 大娛樂勢力非對稱特性表（v7.14 被動平衡校準）

> **v7.14 校準說明（2026-12-17）**：v7.13 常數下 1,000 局正式平衡掃描（100,000 粉絲）顯示被動差距遠大於原估算 +8%～+18%：CJ-Mnet 勝率 48.6%／平均名次 2.96、YG-Black Vault 27.5%／3.12，CUBE-CubeX 0.4%／8.69、JYP-Star 1.0%／7.66 墊底。消融診斷（期望值模型複刻，與 Java 掃描吻合）確認主因：CJ 第二則話題期望效用約 +0.27／回合（0.25 × 0.80 × 1.35）為其全部強度來源；YG `volMult = 1.4` 經 Softmax 指數 Jensen 效應等效約 +31% 市占分子加成，遠超其 `revBonus`；CUBE 成本減免每回合僅省約 0.94M、JYP 忠誠樓板 0.08 皆不足以抵銷。v7.14 僅調整下表被動常數（§3.4 四個全域校準常數與公式不變），校準後 1,000 局實測平均名次差由 5.73 收斂至 0.88、勝率 5.9%～11.9%（見 §7.3 第 5 項）。下表「v7.14 實測名次／勝率」為校準後 1,000 局數據，取代原均衡估算增益。

| 編號 | 公司代號 | 定位風格 | 專屬被動特性與參數修正（v7.14） | v7.14 實測名次／勝率 |
| :---: | :--- | :--- | :--- | :---: |
| `0` | **HYBE-X Capital** | 資本擴張型 | 宣傳預算轉化率 $+13\%$（$\text{promoBonus} = +0.13$，v7.13 為 +0.15） | 5.93／9.7% |
| `1` | **SM-Lab Studio** | 製作工藝型 | 專輯製作水準加成 $+8\%$（$\text{qualityBonus} = +0.08$，不變） | 5.74／10.4% |
| `2` | **JYP-Star Nation** | 大眾口碑型 | 負面輿情衝擊減半（$0.5\times$）＋ 忠誠樓板 $L_{\min} = 0.14$（v7.13 為 0.08） | 5.87／5.9% |
| `3` | **YG-Black Vault** | 精品爆發型 | 社群波動度 $\text{volMult} = 1.15$（v7.13 為 1.4）＋ 精品溢價 $\text{revBonus} = +0.06$（v7.13 為 +0.10） | 6.31／9.1% |
| `4` | **Kakao-Melon Ent.** | 串流生態型 | 數位串流與 IP 分潤加成 $\text{revBonus} = +0.14$（v7.13 為 +0.15） | 5.91／8.9% |
| `5` | **CJ-Mnet ENM** | 媒體霸權型 | 正面輿情 $1.20\times$（v7.13 為 $1.35\times$）＋ 每回合 $20\%$ 機率觸發專屬第二則正面話題、原始衝擊 $[+0.20,\ +0.60]$（v7.13 為 25%、$[+0.50,\ +1.10]$；總和 $N_i$ 受 $[-1.5,\ +1.5]$ clamp 限制） | 6.62／8.8% |
| `6` | **CUBE-CubeX Ent.** | 自給創作型 | 專輯製作費減免 $65\%$（$\text{costRate} = 0.35$，v7.13 為 0.75）＋ 自給創作邊際 $\text{revBonus} = +0.06$ | 5.80／8.3% |
| `7` | **FNC-BandLive Ent.** | 樂團巡演型 | 實體與巡演收益 $\text{revBonus} = +0.12$（搭配世巡策略額外 $+0.06$，不變） | 6.11／8.8% |
| `8` | **Blitzway Studios** | 影視商務型 | 頂級演員代言與商務溢價 $\text{revBonus} = +0.14$（v7.13 為 +0.15） | 5.99／9.1% |
| `9` | **RBW-VocalHaus Ent.** | 聲樂口碑型 | 基礎粉絲忠誠度樓板 $L_{\min} = 0.15$（v7.13 為 0.12） | 5.96／9.1% |
| `10` | **Fantagio-VisualStar** | 雙棲門面型 | 大眾路人粉族群額外效用加成 $S_{10,\text{路人}} = +0.42$（v7.13 為 +0.35） | 5.77／11.9% |

### 3. 回歸策略（`strategyId`）受眾加成與品質費倍率表

| `strategyId` | 策略名稱 | 死忠粉效用 $S_{s,0}$ | 路人粉效用 $S_{s,1}$ | 海外粉效用 $S_{s,2}$ | 品質費倍率 `stratCostMult` | 策略定位 |
| :---: | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| `0` | **全面均衡回歸** | $0.00$ | $0.00$ | $0.00$ | `1.00x` | 無額外成本，穩健應對全市場 |
| `1` | **數位音源主打** | $-0.10$ | $+0.35$ | $+0.05$ | `0.80x` | 降低製作開銷，主攻韓國大眾路人盤 |
| `2` | **全球世巡衝刺** | $0.00$ | $-0.10$ | $+0.45$ | `1.35x` | 高昂製作與海外宣發成本，搶奪高消費海外粉 |
| `3` | **實體簽售特典** | $+0.40$ | $-0.05$ | $-0.10$ | `1.10x` | 鞏固高單價死忠核心粉，提升下回合忠誠慣性 |

### 4. 異質代理人效用函數與相對獲利股價定價公式

#### (1) 預生成異質性粉絲池（伺服器啟動時建立，跨回合固定）
伺服器啟動時使用固定常數種子 `FAN_POOL_SEED = 20261216L` 預生成 `NUM_FANS` 名代理人（100 萬人約佔用 5 MB 記憶體），確保族群比例精準且單一粉絲具備跨回合身份一致性。加權平均消費驗算：$0.2 \times 0.00054 + 0.5 \times 0.00024 + 0.3 \times 0.00054 = 0.00039\text{M}$。

| 族群編號 $g$ | 族群名稱 | 佔比 | 預算權重 $w_{b,g}$ | 品質權重 $w_{q,g}$ | 單人年度消費區間 $\text{spend}_f$（單位：$\text{M}$） |
| :---: | :--- | :---: | :---: | :---: | :--- |
| `0` | **死忠核心粉（Diehard）** | $20\%$ | $0.776$ | $1.60$ | $0.00036 \sim 0.00072\text{M}$（均勻分佈，均值 $0.00054\text{M}$） |
| `1` | **大眾路人粉（Casual）** | $50\%$ | $1.455$ | $0.90$ | $0.00012 \sim 0.00036\text{M}$（均勻分佈，均值 $0.00024\text{M}$） |
| `2` | **海外串流粉（Overseas）** | $30\%$ | $1.164$ | $1.10$ | $0.00036 \sim 0.00072\text{M}$（均勻分佈，均值 $0.00054\text{M}$） |

#### (2) 有效投入、系統性共同衝擊、Logit 效用模型與消費外部選項（Outside Option）
* **有效預算與有效品質（單位：$\text{M}$）**：
$$B_i = \text{budget}_i \cdot (1 + \text{promoBonus}_i), \qquad Q_i = \text{quality}_{\text{effective},i} \cdot (1 + \text{qualityBonus}_i)$$
* **總成本分段函數（判定優先序：強制重整 $>$ 主動休團 $>$ 正常回歸）**：
$$\text{cost}_i = \begin{cases}
\min\big(8.0,\ 0.5\,\text{cash}_i^{(t-1)}\big), & \text{強制重整}\ (\text{cash}_i^{(t-1)} < 5.0) \\[4pt]
\text{ECO\_OPEX} = 8.0, & \text{主動休團}\ (\text{ecoFlag}_i = 1) \\[4pt]
\min\Big(\text{cash}_i^{(t-1)},\ \max\big(8.0,\ \text{budget}_i + \text{quality}_{\text{effective},i} \cdot 2.5 \cdot \text{costRate}_i \cdot \text{stratCostMult}(\text{strategy}_i)\big)\Big), & \text{正常回歸}
\end{cases}$$
（此處 $\text{quality}_{\text{clamped},i}$ 指經 §5.2 `PKT_DECISION` 先 clamp 至 `3.0` 後的初始製作水準（**未經過資金防呆裁剪**）；該值用於計算原始總成本以判斷是否超支。若超支則進一步下修得到最終生效值 $\text{quality}_{\text{effective},i}$，$Q_i$ 應使用 $\text{quality}_{\text{effective},i}$。）
（`min(cash, ...)` 為最終保護機制：由於 $\text{quality}_{\text{effective}}$ 已透過 §5.2 資金防呆裁剪確保總成本不超過現有現金，此處 `min(cash, ...)` 理論上不會觸發，僅作為防禦性保護存在。）

> **v7.12 修訂說明（M1、M2）**：將 §3.4(2) 有效品質 $Q_i$ 與總成本分段函數正常回歸段統一改為使用最終生效值 $\text{quality}_{\text{effective},i}$，並修正註解以明確區分 $\text{quality}_{\text{clamped},i}$（clamp 後初始值）與 $\text{quality}_{\text{effective},i}$（資金防呆裁剪後最終生效值）；同時補充說明 `min(cash, ...)` 僅作為防禦性最終保護機制存在。

* **單一粉絲 $f$（所屬族群 $g$）對公司 $i$ 的效用值（Logit 尺度，$\tau = 1.0$）**：
$$U_{f,i} = \underbrace{w_{b,g}\ln(1 + B_i) + w_{q,g}Q_i + S_{\text{strategy}_i,\,g} + L_i + N_i}_{\text{確定性基礎效用 }\text{baseU}[g][i]\text{（迴圈外預計算）}} + \varepsilon_{f,i}$$
* **系統性共同衝擊＋個體雜訊**（取 $\sigma_{\text{base}} = 0.75$、共同衝擊係數 $\alpha = 0.40$）：
$$\varepsilon_{f,i} = \sigma_{\text{base}}\,\text{volMult}_i\left(\alpha Z_i^{(t)} + \sqrt{1 - \alpha^2}\,z_{f,i}\right), \qquad Z_i^{(t)} \sim \mathcal{N}(0, 1)\text{（每回合每社共用）}$$
* **相對基線忠誠慣性**（依上回合**期望人數市占** $\text{prevHeadShare}_i = \text{heads}_i^{(t-1)} / N$ 計算，首回合為 $1/11$；v7.13 校準後 gain 為 `1.25`、clamp 為 $[-0.15, +0.08]$）：
$$L_i = \max\Big(L_{\min,i},\ \text{clamp}\big(1.25\,(\text{prevHeadShare}_i - \tfrac{1}{11}),\ -0.15,\ +0.08\big)\Big)$$

> **v7.13 校準理由（2026-12-17）**：v7.12 以單步回饋增益 $3.5 \cdot p(1-p) \approx 0.29 < 1$ 論證忠誠慣性不會滾雪球，但該論證忽略 clamp 上限 $+0.20$ 的效用加成會在領先者市占維持高檔時連續多回合墊在 Softmax 指數上，再經相對獲利股價公式複利；支配性掃描消融實驗證實忠誠慣性為高投入端雪球主因（關閉後固定 75M 期末股價由約 304 降至約 85）。故 v7.13 將 gain 下修為 `1.25`、上限下修為 `+0.08`（下限 $-0.15$ 不變），並同步下修宣傳權重與 cashScore 係數。
* **突發輿情衝擊 $N_i$（僅當回合有效，不跨回合累積）**：每回合由獨立事件流 `rngEvent` 均勻隨機抽取 1 則新聞（`target = rngEvent.nextInt(11)`，可重複抽中同一家），基礎衝擊 $\text{shock}_1 \in [-1.10,\ +1.10]$。若 CJ-Mnet（`id = 5`）本回合未休團，額外擲骰 `rngEvent.nextDouble() < 0.20`，觸發時直接對 CJ-Mnet 施加第二則正面話題衝擊 $\text{shock}_2 \in [+0.20,\ +0.60]$（$\text{shock}_2$ 為未加成之原始值，同樣須套用 CJ-Mnet 的 $1.20\times$ 正面加成；v7.14 校準，v7.13 為機率 0.25、$[+0.50,\ +1.10]$、$1.35\times$）。所有單筆正面衝擊對 CJ-Mnet 乘以 $1.20\times$，負面衝擊對 JYP-Star 乘以 $0.50\times$，最後對該公司當回合的總輿情衝擊施加硬性邊界限制：
$$N_i = \text{clamp}\Big(\text{rawShock}_i \cdot \text{eventMult}_i + \mathbb{I}(i = 5 \land \text{triggered}_2)\cdot \text{shock}_2 \cdot 1.20,\ -1.5,\ +1.5\Big)$$
其中 $\text{rawShock}_i$ 為當回合第一則新聞對公司 $i$ 造成的衝擊（未被選中則為 $0$），$\text{eventMult}_i$ 於正面時 CJ-Mnet 為 $1.20$、負面時 JYP-Star 為 $0.50$、其餘情況皆為 $1.0$。輿情被動常數集中於 `GameConfig`（`CJ_NEWS_MULT`、`CJ_SECOND_TOPIC_PROB`、`CJ_SECOND_SHOCK_MIN/MAX`、`JYP_NEGATIVE_MULT`）。
* **消費外部選項（Outside Option）**：為避免市場集體擺爛時仍無條件瓜分全部潛在消費池，Softmax 分母額外納入一個「不消費」虛擬選項，其保留效用獨立定義於 `GameConfig.OUTSIDE_UTILITY[3]`，校準目標為基準態（`budget = 37.0M`, `quality = 1.5`）退出率約 $8\%$：
$$u^{out} = [\,5.266,\ 6.763,\ 5.972\,] \qquad (g = 0, 1, 2)$$

#### (3) 數值穩定 Softmax、同口徑雙重歸約與相對獲利股價公式
* **含外部選項之最大減法 Softmax 與雙重歸約累加（內部全採 `double`，單位：$\text{M}$）**：
$$M_f = \max\big(u^{out}_g,\ \max_j U_{f,j}\big)$$
$$P_{f,i} = \frac{\exp\big((U_{f,i} - M_f) / \tau\big)}{\exp\big((u^{out}_g - M_f) / \tau\big) + \sum_{k=0}^{10} \exp\big((U_{f,k} - M_f) / \tau\big)}$$
$$\text{rev}_i = \text{base}(\overline{\text{invest}}) + \sum_{f=1}^{N} P_{f,i}\,\text{spend}_f\,\big(1 + \text{revBonus}_i(\text{strategy}_i)\big), \qquad \text{heads}_i = \sum_{f=1}^{N} P_{f,i}$$
其中 $\sum_{i=0}^{10} P_{f,i} < 1$，單名粉絲之退出機率（退出率）為 $1 - \sum_{i=0}^{10} P_{f,i}$。`rev` 與 `heads` 僅對 11 家真實公司累加（虛擬外部選項不計營收、不計人數）；`prevHeadShare` 維持 `heads_i / N`（分母為全體粉絲，含退出者），使整體市場萎縮時忠誠度同步下降。
* **公司現金與累計總營收更新**：
$$\text{cash}_i^{(t)} = \max\Big(0.0,\ \text{cash}_i^{(t-1)} - \text{cost}_i + \text{rev}_i\Big), \qquad \text{cumRev}_i^{(t)} = \text{cumRev}_i^{(t-1)} + \text{rev}_i$$
（若該回合因 `ERR_SIMULATION_FAILED` 被跳過，則 $\text{cumRev}_i^{(t)} = \text{cumRev}_i^{(t-1)}$，不執行本式；此特例與 §2.3 結算失敗復原機制第 (d) 點一致。）
* **相對獲利導向股價定價公式（分母由 `10.0` 調升為 `40.0`，使一般競爭區間落在不飽和區，單回合 $\pm 25\%$ 回歸極端值保護角色）**：
$$\text{profit}_i = \text{rev}_i - \text{cost}_i, \qquad \overline{\text{profit}} = \frac{1}{11}\sum_{k=0}^{10} \text{profit}_k, \qquad \text{profitDev}_i = \text{clamp}\left(\frac{\text{profit}_i - \overline{\text{profit}}}{40.0},\ -2.0,\ +2.0\right)$$
$$\text{cashScore}_i = \text{clamp}\left(\ln\left(\frac{\max(\text{cash}_i^{(t)},\ 1.0)}{\text{INITIAL\_CASH}}\right),\ -1.5,\ +1.5\right)$$
$$\text{rate}_i = \text{clamp}\big(0.12\,\text{profitDev}_i + 0.04\,\text{cashScore}_i,\ -0.25,\ +0.25\big)$$

（v7.13 校準：cashScore 係數由 v7.12 的 `0.08` 下修為 `0.04`，降低現金存量對股價的二次複利；宣傳預算權重 $w_{b,g}$ 同步由 $[0.80, 1.50, 1.20]$ 全體 ×0.97 為 $[0.776, 1.455, 1.164]$。）
$$\text{Price}_i^{(t)} = \text{clamp}\Big(\text{Price}_i^{(t-1)} \cdot (1 + \text{rate}_i),\ 10.0,\ 9999.0\Big)$$

---

## 四、 核心流程與多執行緒架構圖

### 1. 遊戲單回合核心運作流程圖

```mermaid
flowchart LR
    Start(["啟動 Server (Port 8888)"]) --> Lobby["玩家進入 3x4 連線大廳 (PKT_JOIN)"]
    Lobby --> Init["初始化賽季 (Round 1, 現金 $100M, 股價 $100)"]

    subgraph Loop ["單回合循環 (決策窗口 12 秒)"]
        direction LR
        D1["1. 合併 nextRoundBuffer<br/>開放玩家提交 PKT_DECISION"]
        D2["2. 狀態切為 LOCKED<br/>超支裁減、成本地板與休團/重整檢核"]
        D3["3. 抽取突發輿情事件<br/>廣播 PKT_NEWS_EVENT"]
        D4{"4. 算力模式?"}
        P1["ForkJoinPool 平行模擬<br/>(16 切片確定性種子)"]
        P2["單執行緒循序模擬<br/>(相同 16 切片種子)"]
        SimCheck{"結算成功?<br/>(<=10s 且無例外)"}
        FailBranch{"ERR_SIMULATION_FAILED<br/>Round == 12?"}
        D5["5. 雙重歸約與相對獲利結算<br/>更新現金、累計營收與股價"]
        D6["6. 廣播 PKT_MARKET_TICK<br/>(Payload 148B / 總長 154B)"]

        D1 --> D2 --> D3 --> D4
        D4 -- "多執行緒" --> P1 --> SimCheck
        D4 -- "單執行緒" --> P2 --> SimCheck
        SimCheck -- "成功" --> D5 --> D6
        SimCheck -- "例外或逾時" --> FailBranch
        FailBranch -- "否 (Round < 12, Round + 1，先廣播 PKT_ROUND_START 通知新回合)" --> D1
    end

    Init --> D1
    D6 --> EndCheck{"Round >= 12?"}
    EndCheck -- "否 (Round + 1)" --> D1
    EndCheck -- "是" --> Over(["廣播 PKT_GAME_OVER (138B)<br/>30秒後自動開啟新賽季"])
    FailBranch -- "是 (Round 12 跳過)" --> Over
```

（若 `Round < 12` 發生 `ERR_SIMULATION_FAILED`，重置回 `DECIDING` 且 `Round` 遞增 `1`，並先廣播 `PKT_ROUND_START` 通知新回合開始；若失敗發生於 `Round 12`，跳過 `SIMULATING` 直接進入 `GAME_OVER` 且不廣播 `PKT_ROUND_START`，詳見 §2.3 結算失敗復原機制第 (c) 點。）

### 2. Client-Server 網路通訊與非阻塞寫出時序圖

```mermaid
sequenceDiagram
    autonumber
    actor Player as "玩家 (FX Thread)"
    participant Net as "NetworkClient (背景監聽 + 雙向心跳)"
    participant Reader as "Server Reader (CachedThreadPool)"
    participant Writer as "Session Writer (有界佇列 64 幀)"
    participant Ticker as "單發排程器 (Single-Shot)"
    participant Engine as "SimulationEngine (自建 ForkJoinPool)"

    Player->>Net: 選擇公司並點擊「加入戰情室」
    Net->>Reader: TCP 連線 (TCP_NODELAY) + 發送 PKT_JOIN (含協定版本)
    Reader->>Reader: synchronized 原子搶位檢核
    Reader->>Writer: 放入 PKT_JOIN_RESULT (含歷史股價快照) 與 PKT_LOBBY_STATE
    Writer-->>Net: 循序寫出完整長度前綴幀
    Net->>Player: invokeLater() 切換至戰情室並繪製歷史曲線

    loop 大廳等待與回合決策互動
        Net->>Reader: 每 15s 發送 PKT_HEARTBEAT (6B)
        Reader->>Writer: 原樣回送 PKT_HEARTBEAT (維持雙端活性)
        Player->>Net: 調整預算/品質/策略 或 發送聊天訊息
        Net->>Reader: 發送 PKT_DECISION / PKT_CHAT
        Reader->>Writer: 回傳 PKT_DECISION_ACK / 廣播 PKT_CHAT
    end

    loop 單發自我鏈接市場結算
        Ticker->>Ticker: 短鎖切為 LOCKED 並深拷貝快照，迴圈外預計算 baseU[3][11]
        Ticker->>Writer: 廣播 PKT_NEWS_EVENT
        Ticker->>Engine: 鎖外呼叫 simulate(16 Chunks, 100萬粉絲)
        Engine-->>Ticker: 循序歸約回傳營收 double[11] 與期望人數 double[11]
        Ticker->>Ticker: 短鎖更新現金、累計營收與相對獲利股價，排程下一回合
        Ticker->>Writer: 廣播 PKT_MARKET_TICK (Payload 148B)
        Writer-->>Net: 寫出封包幀
        Net->>Player: runLater() 重繪股價折線圖與動態 TableView 排行榜
    end
```

### 3. 百萬粉絲確定性切片與迴圈外提架構圖

```mermaid
flowchart LR
    Pre["回合鎖定後預計算 (Loop Hoisting)：<br/>baseU[3][11]、sys[11]、revMult[11]"] --> Split["固定 16 切片切分：<br/>每塊 62,500 人（以 100 萬為例）"]

    subgraph Workers ["自建 ForkJoinPool(cores) 平行工作執行緒"]
        direction TB
        C0["Chunk 0：粉絲 0 ~ 62,499<br/>種子 mix(gameId, round, 0)"]
        C1["Chunk 1：粉絲 62,500 ~ 124,999<br/>種子 mix(gameId, round, 1)"]
        C15["Chunk 15：粉絲 937,500 ~ 999,999<br/>種子 mix(gameId, round, 15)"]
    end

    Split --> C0 & C1 & C15

    subgraph Inner ["內層熱迴圈（零 ln 呼叫）"]
        direction TB
        F1["1. 讀取預生成族群 g 與消費額 spend_f"]
        F2["2. U_i = baseU[g][i] + sys[i] + indNoise_i"]
        F3["3. 含外部選項減 max Softmax 同口徑累加至<br/>chunkRevs[c][i] 與 chunkHeads[c][i]"]
        F1 --> F2 --> F3
    end

    C0 -.-> Inner
    C1 -.-> Inner
    C15 -.-> Inner

    C0 & C1 & C15 --> Reduce["循序歸約（c = 0 → 15 固定順序）：<br/>嚴禁 parallel().reduce()，確保同 JVM Bit-Exact"]
    Reduce --> Out(["輸出：11 社營收 double[11] 與期望人數 double[11]"])
```

---

## 五、 Length-Prefixed TCP 二進位通訊協定規格表

### 1. 通用封包幀格式、防禦性檢核與錯誤碼常數表
為徹底杜絕半寫出錯位與惡意記憶體配置攻擊，所有封包均先序列化至 `ByteArrayOutputStream` 驗證長度後，再透過每條連線專屬的 `LinkedBlockingQueue<byte[]>(64)` 循序寫出（當佇列已滿 `offer()` 回傳 `false` 時，判定為慢速異常客戶端並立即斷線由 AI 接管）：
* **幀標頭結構（固定 `6 Bytes`）**：`[payloadLen: int (4B)]` `[packetId: short (2B)]` `[payload: byte[payloadLen]]`（其中 `payloadLen` **不含** `6 B` 標頭本身長度）。
* **字串編碼與長度上限**：所有字串統一採用 Java **modified UTF-8**（`DataOutputStream.writeUTF` / `DataInputStream.readUTF`，含 2B 長度前綴），並限制編碼後位元組長度：`headline` $\le 256\text{ B}$、`message` $\le 512\text{ B}$、`playerName` $\le 64\text{ B}$、`PKT_ERROR` 的 `reason` $\le 256\text{ B}$；其中 `playerName` 僅允許**可列印 ASCII 與常用 Unicode 文字，明確拒絕所有控制字元**（如 `\u0000`–`\u001F`、`\u007F`）。
* **安全上限與防禦性檢核**：讀取端強制檢查 `0 <= payloadLen <= 8192`（最大合法幀為滿員 `PKT_LOBBY_STATE` 約 `5.7 KB`）；**`NaN` / `Infinity` 數值檢核僅套用於 Client $\rightarrow$ Server 的 `PKT_DECISION` 欄位（`budget`、`quality`）**，不套用於 Server $\rightarrow$ Client 的統計欄位（如 `computeMs`）。若超出範圍或出現非法數值，伺服器回傳 `PKT_ERROR(ERR_INVALID_PARAM)` 或關閉該異常 `Socket` 並由 AI 接管席次。
* **連線活性與低延遲設定**：兩端皆開啟 `socket.setTcpNoDelay(true)`；伺服器設定 `SoTimeout = 45,000 ms`、客戶端設定 `SoTimeout = 60,000 ms`，客戶端每 `15,000 ms` 發送雙向 `PKT_HEARTBEAT` 維持大廳與賽後等待期間連線不中斷。客戶端收到 `PKT_HEARTBEAT` 回覆時，**直接於網路監聽執行緒處理並重置逾時狀態，不經由 `Platform.runLater`**。

#### `PKT_ERROR` 錯誤碼（`errorCode`）常數定義表

| 常數名稱 | 數值 | 觸發條件 | Client 端建議處理行為 |
| :--- | :---: | :--- | :--- |
| `ERR_SEAT_TAKEN` | `1` | 欲搶佔之公司席次已被其他真人玩家佔用，或 `companyId = -1` 但 11 席全為真人玩家 | 彈出提示訊息並停留在連線大廳，重新選擇空位或 AI 席次 |
| `ERR_VERSION_MISMATCH` | `2` | `PKT_JOIN` 之 `protoVer` 與伺服器協定版本（`PROTOCOL_VERSION = 1`）不符 | 顯示版本不符錯誤訊息，關閉連線並停止自動重試 |
| `ERR_NOT_HOST` | `3` | 非房主玩家嘗試發送 `PKT_MODE_SWITCH` | 顯示權限不足警告訊息，恢復切換開關為唯讀狀態 |
| `ERR_INVALID_PARAM` | `4` | 決策含非法策略 ID、非法 `ecoFlag`、非法 `companyId`、非法模式值、client 冒用 `senderCompanyId = -1` 或與 `assignedId` 不符、控制字元、非有限數值（`NaN`/`Infinity`）或結構性越界欄位（如 `payloadLen > 8192`、`historyLen > 13`、`targetCompanyId` 非 `0..10` 等） | 顯示參數錯誤提示並保留原合法滑桿值，玩家修正後可重試 |
| `ERR_RATE_LIMITED` | `5` | `PKT_CHAT`（$> 2$ 則／秒）或 `PKT_DECISION`（$> 10$ 次／秒）超標 | 於介面低調提示「操作過於頻繁，請稍候再試」，暫緩送出 |
| `ERR_SERVER_SHUTDOWN` | `6` | 伺服器主控台執行 `shutdown` 優雅關閉 | 顯示伺服器關閉公告，關閉連線並切換回初始連線介面 |
| `ERR_SIMULATION_FAILED` | `7` | 市場模擬拋出例外或執行逾時（$> 10,000\text{ ms}$） | 顯示「本回合結算異常，已跳過並進入下一回合決策」提示 |

（註：`budget`/`quality` 的有限值超範圍不觸發 `ERR_INVALID_PARAM`，而是由 §5.2 `PKT_DECISION` 的裁剪邏輯處理並於 `PKT_DECISION_ACK` 回傳生效值。）

### 2. 完整 15 種封包定義表

| ID | 封包常數名稱 | 方向 | Payload 欄位結構 | Payload 長度 | 總幀長 | 功能說明 |
| :-: | :--- | :-: | :--- | :---: | :---: | :--- |
| `1` | `PKT_JOIN` | C $\rightarrow$ S | `[protoVer: int]` `[companyId: int]` `[playerName: UTF]` | 變動 | 變動 | 伺服器支援的協定版本常數為 `PROTOCOL_VERSION = 1`（定義於 `Protocol.java`）；client 送 `protoVer != 1` 時回傳 `PKT_ERROR(ERR_VERSION_MISMATCH)` 並關閉連線。版本檢查於 Main Accept 執行緒完成：若 `protoVer` 不符，走「無 Session 的例外寫出路徑」——直接以 `socket.getOutputStream()` 同步寫出 `PKT_ERROR(ERR_VERSION_MISMATCH)` 幀（不經 Writer 佇列、不建立 `ClientSession`），寫出後立即關閉 `Socket`。`companyId` 合法值域為 `0..10`（對應 11 家公司），其他值回傳 `PKT_ERROR(ERR_INVALID_PARAM)`；若 client 想隨機分配空位，可送 `companyId = -1`，伺服器隨機選取一個空位或 AI 席次並於 `PKT_JOIN_RESULT` 回傳實際 `assignedId`；若 `companyId = -1` 但場上已無可分配席次（11 席全為真人玩家），回傳 `PKT_ERROR(ERR_SEAT_TAKEN)`，不建立 `ClientSession`。此路徑與 `protoVer` 不符相同，走無 Session 的例外寫出路徑——直接以 `socket.getOutputStream()` 同步寫出 `PKT_ERROR(ERR_SEAT_TAKEN)` 幀（不經 Writer 佇列、不建立 `ClientSession`），寫出後立即關閉 `Socket`。`playerName` 限可列印 ASCII + 常用 Unicode（禁控制字元，編碼後 $\le 64\text{ B}$）。原子搶位之 `synchronized` 區塊僅涵蓋「檢查席次 + 標記佔用 + 決定 `assignedId`」，封包寫出一律在鎖外執行 |
| `2` | `PKT_JOIN_RESULT` | S $\rightarrow$ C | `[ok: boolean]` `[assignedId: int]` `[isHost: boolean]` `[round: int]` `[remainMs: int]` `[activeMode: int]` `[fanCount: int]` `[cash: float[11]]` `[historyLen: int]` `[priceHistory: float[historyLen][11]]` | 變動 | 變動 | 回傳加入結果與即時狀態快照。`fanCount` 在即時對戰中恆為 `1,000,000`，與 `PKT_MARKET_TICK` 的 `fanCount` 一致，供 client 顯示當前模擬規模。`activeMode` 恆為「最近一次 `PKT_ROUND_START` 時生效的模式」（即正在結算的 `SIMULATING` 回合或正在決策的 `DECIDING` 回合所用模式；即使玩家於 `SIMULATING` 期間重連，亦回傳該正在結算回合之模式，而非下一回合將生效之模式）。`priceHistory[0]` 為初始 `100.0`，`priceHistory[k]` 為 Round `k` 結算後股價，`historyLen` 範圍 `0 <= historyLen <= 13`；結算中 `remainMs = 0` |
| `3` | `PKT_LOBBY_STATE` | S $\rightarrow$ All | `[hostCompanyId: int]` `[seatType: byte[11]]` `[playerNames: UTF[11]]` | 變動 | 變動 | 同步房主權限與 11 格席次狀態（`0`=空位、`1`=真人玩家、`2`=AI 接管）。新局清空時 `hostCompanyId = -1`（無房主狀態），且 `playerNames[i]` 一律填入空字串 `""`（嚴禁 `null`，避免 `writeUTF(null)` 拋出 `NullPointerException`） |
| `4` | `PKT_ROUND_START` | S $\rightarrow$ 已加入者 | `[round: int]` `[windowMs: int]` `[activeMode: int]` | **12 B** | **18 B** | 通知回合開始、決策倒數毫秒數與本回合實際生效算力模式（v7.16 新增 activeMode，非房主／中途加入者於回合開始即同步模式標籤；客戶端依本地時鐘起算倒數，免除跨機時鐘誤差） |
| `5` | `PKT_DECISION` | C $\rightarrow$ S | `[companyId: int]` `[budget: float]` `[quality: float]` `[strategyId: int]` `[ecoFlag: byte]` | **17 B** | **23 B** | 提交回歸決策。`budget` 與 `quality` 的合法範圍依 §3.1 定義（`budget` $\in [0, \text{cash}]$、`quality` $\in [0.5, 3.0]$，步進 `0.1`）。**先將 `quality` clamp 至 `3.0` 得到 $\text{quality}_{\text{clamped}}$；以 $\text{quality}_{\text{clamped}}$ 計算原始總成本 $\text{budget} + \text{quality}_{\text{clamped}} \times 2.5 \times \text{costRate} \times \text{stratCostMult}$；若超過現有現金（含 `budget > cash` 的特例），則依 §3.1 的資金防呆裁剪邏輯下修（先保留 $\text{quality}_{\text{clamped}}$ 並下修 `budget`；若仍不足支付品質費，則等比例下調 $\text{quality}_{\text{clamped}}$）得到最終生效值 $\text{quality}_{\text{effective}}$。所有裁剪後的實際生效值於 `PKT_DECISION_ACK` 的 `clampedBudget` / `clampedQuality` 回傳（其中 `clampedQuality` 對應 $\text{quality}_{\text{effective}}$）；若為 `NaN` / `Infinity`，則回傳 `PKT_ERROR(ERR_INVALID_PARAM)`**。`strategyId` 合法值域為 `0..3`，超出範圍回傳 `PKT_ERROR(ERR_INVALID_PARAM)`。`ecoFlag` 合法值域為 `0`（正常回歸）或 `1`（主動休團），其他值回傳 `PKT_ERROR(ERR_INVALID_PARAM)`。當 `ecoFlag = 1`（主動休團）時，客戶端統一送出 `budget = 0.0f`、`quality = 0.0f`，伺服器端仍執行防禦性強制歸零檢核。per-connection 限頻每秒最多 10 次，超過則丟棄並回傳 `PKT_ERROR(ERR_RATE_LIMITED)` |
| `6` | `PKT_DECISION_ACK` | S $\rightarrow$ C | `[acceptedRound: int]` `[queuedForNext: boolean]` `[clampedBudget: float]` `[clampedQuality: float]` | **13 B** | **19 B** | 回傳決策確認與經資金防呆裁剪後的實際生效數值（**其中 `clampedQuality` 對應最終生效值 $\text{quality}_{\text{effective}}$**；`queuedForNext = true` 時，`clampedBudget`/`clampedQuality` 為下一回合的裁剪後值，非當前回合）；若為休團（`ecoFlag = 1`），`clampedBudget` 與 `clampedQuality` 一律回傳 `0.0f` |
| `7` | `PKT_MODE_SWITCH` | C $\rightarrow$ S | `[parallelMode: int]`（`0`=單執行緒, `1`=多執行緒） | **4 B** | **10 B** | 僅限房主（`hostCompanyId`）可發送（否則回傳 `ERR_NOT_HOST`）；`parallelMode` 僅接受 `0` 或 `1`，其他值回傳 `PKT_ERROR(ERR_INVALID_PARAM)`。變更於下一回合 `PKT_ROUND_START` 後生效；若期間發生 `ERR_SIMULATION_FAILED` 導致該回合被跳過（`Round` 遞增 `1`），房主先前切換的模式仍於「失敗跳過後的下一回合 `PKT_ROUND_START`」生效，不因跳過而遺失 |
| `8` | `PKT_MARKET_TICK` | S $\rightarrow$ All | `[round: int]` `[activeMode: int]` `[fanCount: int]` `[cash: float[11]]` `[prices: float[11]]` `[revenues: float[11]]` `[computeMs: float]` | **148 B** | **154 B** | 廣播最新回合財報、股價、算力模式與純計算耗時。`activeMode` 值域為 `0`（單執行緒）或 `1`（多執行緒），與 `PKT_MODE_SWITCH` 的 `parallelMode` 一致。`fanCount` 在即時對戰中恆為 `1,000,000`，此欄位主要供離線 `BenchmarkRunner` 不同規模測試使用，客戶端顯示時可據此標示當前模擬規模 |
| `9` | `PKT_NEWS_EVENT` | S $\rightarrow$ All | `[targetCompanyId: int]` `[headline: UTF]` | 變動 | 變動 | 廣播突發 K-POP 輿情快訊至各玩家頂部跑馬燈（`headline` modified UTF-8 編碼後 $\le 256\text{ B}$） |
| `10` | `PKT_CHAT` | 雙向 | `[senderCompanyId: int]` `[message: UTF]` | 變動 | 變動 | 社長聊天室發言（`senderCompanyId = -1` 僅限 server 主動發送系統公告；client 送 `senderCompanyId = -1` 視為非法，回傳 `PKT_ERROR(ERR_INVALID_PARAM)`，不予廣播；client 送 `PKT_CHAT` 時，`senderCompanyId` 必須等於該連線的 `assignedId`（即玩家自身操盤的公司 ID），否則回傳 `PKT_ERROR(ERR_INVALID_PARAM)`，不予廣播；`message` modified UTF-8 編碼後 $\le 512\text{ B}$）。per-connection 限頻每秒最多 2 則（各 Session 獨立維護 `lastChatTimestamps`），超標時丟棄該訊息並回傳 `PKT_ERROR(ERR_RATE_LIMITED)`，不予廣播 |
| `11` | `PKT_PLAYER_LEFT` | S $\rightarrow$ All | `[companyId: int]` `[newHostId: int]` | **8 B** | **14 B** | 通知玩家斷線並由 AI 接管（`seatType = 2`）。若斷線者非房主，`newHostId` 為當前房主 ID（不變）；若斷線者為房主，`newHostId` 為新移交之房主 ID（若無其他真人玩家則為 `-1`）。原玩家重連時視為新玩家，需重新 `PKT_JOIN` |
| `12` | `PKT_ERROR` | S $\rightarrow$ C | `[errorCode: int]` `[reason: UTF]` | 變動 | 變動 | 依 §5.1 錯誤碼常數表（`1`～`7`）回傳警告訊息（`reason` modified UTF-8 編碼後 $\le 256\text{ B}$） |
| `13` | `PKT_GAME_OVER` | S $\rightarrow$ All | `[rankedCompanyIds: int[11]]` `[finalPrices: float[11]]` `[cumulativeRevenues: float[11]]` | **132 B** | **138 B** | 第 12 回合結束後公布 11 社最終排名、股價與累計總營收（展示 30 秒後保留連線但清空席次並切回大廳） |
| `14` | `PKT_HEARTBEAT` | 雙向 | *（空負載）* | **0 B** | **6 B** | 客戶端每 15 秒發送，伺服器原樣回送以重置雙方 `SoTimeout` |
| `15` | `PKT_LEAVE` | C $\rightarrow$ S | *（空負載）* | **0 B** | **6 B** | v7.17 主動返回大廳：玩家席次轉 AI 接管（房主移交）、觀戰者結束觀戰；連線保留可重新 JOIN。舊版伺服器回 `ERR_INVALID_PARAM` |

> **v7.12 修訂說明（M1）**：於 §5.2 `PKT_DECISION` 與 `PKT_DECISION_ACK` 明確區分 $\text{quality}_{\text{clamped}}$（clamp 至 `3.0` 後的初始值，用於計算原始總成本）與 $\text{quality}_{\text{effective}}$（資金防呆裁剪後的最終生效值，對應 `clampedQuality` 回傳欄位）。所有封包位元組長度均未變動。

---

> **v7.17 觀戰／返回大廳修訂**：`PKT_JOIN` 的 `companyId = -2` 為純觀戰（不佔席次、不觸發開局、`PKT_JOIN_RESULT.assignedId = -2`）；觀戰者收遊戲廣播（回合／財報／聊天／新聞／賽季結束）但決策與聊天回 `ERR_INVALID_PARAM`。新增 `PKT_LEAVE`（15）主動返回大廳。`PROTOCOL_VERSION` 維持 1，既有 14 種封包格式不變；舊客戶端不送 -2／15 即完全相容。
>
> **v7.16 連線／大廳修訂**：TCP 連線建立即建立未加入 session（`assignedId = -1`）並先送 `PKT_LOBBY_STATE`，大廳在 JOIN 前即可顯示即時席次；`PKT_JOIN` 失敗（版本不符、滿席／被佔、非法參數）只回 `PKT_ERROR`、保留連線可換席重試（舊版交握失敗即斷線，且連線查看席次永遠收不到狀態）。未加入 session 只收 `PKT_LOBBY_STATE` 與關機通知，遊戲封包（回合／財報／聊天／新聞／賽季結束）僅廣播已加入者（v7.17 起含觀戰者）。總 session 上限 64。`LOBBY_WAIT`／`GAME_OVER` 相位提交決策直接回 `ERR_INVALID_PARAM`（舊版排入 buffer 後被 reset 清空，ACK 卻宣稱下一回合生效）。

---

## 六、 JavaFX 戰情室介面規劃

客戶端透過 JavaFX `StackPane` 管理兩個核心畫面，並採用深色金融終端機配色（背景 `#181A20`，`warroom.css`）：

1. **連線大廳（Lobby View）**：
   * 上方為伺服器 IP、Port、社長暱稱輸入欄，以及目前連線狀態指示燈。
   * 中央採 **`3 × 4` 網格卡片配置**展示 11 家娛樂公司的被動加成與即時席次狀態（`[空位可選]` / `[真人操盤中]` / `[AI 託管中，可搶位]`），第 12 格為「隨機分配空位」快捷卡。玩家點擊「隨機分配空位」快捷卡後，client 送出 `PKT_JOIN` 且 `companyId = -1`，由伺服器隨機選取一個空位或 AI 席次並於 `PKT_JOIN_RESULT` 回傳實際 `assignedId`。
2. **娛樂資本戰情室（War Room View — `BorderLayout` 五區配置）**：
   * **北區（NORTH）**：顯示當前回合數（`Round X / 12`）、本地倒數計時條（狀態列以 FlowPane 換行，視窗縮至最小寬不截斷）、**「多執行緒平行 vs. 單執行緒」切換按鈕**（非房主顯示為唯讀狀態標籤）、結算耗時（ms）與模擬規模標示（讀取 `fanCount`），以及突發輿情跑馬燈。顯示 `computeMs` 時應標註當前算力模式（如 `[單核] 1234ms` 或 `[多核] 156ms`），避免玩家混淆單／多執行緒耗時差異；前 5 回合 JIT 暖機期之 `computeMs` 標註為「暖機中」（隱藏具體毫秒數或以灰色弱化提示）。
   * **中區（CENTER）**：自繪 JavaFX `Canvas` 股價走勢圖，採用**焦點凸顯繪圖法**——玩家自身操盤的公司線條加粗（`3.5px`）並標示即時股價標籤，其餘 10 家對手以半透明細線呈現，並支援切換「僅顯示前 5 強 / 顯示全部 11 家」。
   * **東區（EAST）**：自動依股價高低動態排序的 `TableView` 財報排行榜（含名次 `#1~#11`、公司名稱、操盤者標籤 `[玩家/AI]`、當前股價、單季漲跌幅與帳上現金餘額）。
   * **南區（SOUTH）**：回歸策略操作台（宣傳預算滑桿、製作水準滑桿、4 種回歸策略單選鈕、即時預估總成本檢核標籤、主動休團開關與「提交決策」按鈕）。
     * **即時預估總成本檢核標籤與裁剪提示**：若 server 回傳的 `PKT_DECISION_ACK` 之 `clampedBudget`/`clampedQuality` 與 client 送出值不同，client 應在即時預估總成本檢核標籤旁顯示「伺服器已裁剪」提示（如灰色小字或圖示），讓玩家得知實際生效值；若 `queuedForNext = true`（表示該決策是在 `LOCKED` 或 `SIMULATING` 期間提交，被排入下一回合），則 `clampedBudget`/`clampedQuality` 為下一回合的裁剪後值，client 顯示「伺服器已裁剪」提示時應標註「（下一回合生效）」，避免玩家誤解為當前回合已生效。此提示不影響休團時 `ecoFlag = 1` 忽略裁剪提示的規則（因休團時 client 統一送 `0.0f`，server 回傳 `0.0f`，兩者相同，不會觸發此提示）。
     * **防連發 Debounce 規範**：debounce（建議 `200 ms`）應套用於**所有觸發 `PKT_DECISION` 的 UI 操作（滑桿拖動、提交按鈕點擊、策略切換）**，避免任何操作路徑觸發 per-connection 每秒 10 次的限頻（`ERR_RATE_LIMITED`）；若玩家明確點擊「提交決策」按鈕，可略過 debounce 延遲立即送出，但客戶端仍須確保每秒總提交次數不超過 10 次。
     * **休團 ACK 裁剪提示處理**：收到 `PKT_DECISION_ACK` 時，若自身送出的 `ecoFlag = 1`，應忽略 `clampedBudget` / `clampedQuality` 回傳 `0.0f` 的裁剪提示（因休團歸零屬預期行為，不顯示「預算被下修」警告）。此忽略僅適用於 `PKT_DECISION_ACK` 的裁剪提示，不影響 `PKT_ERROR(ERR_INVALID_PARAM)` 的顯示；若伺服器回傳 `ERR_INVALID_PARAM`（如休團時異常誤送 `NaN`），客戶端仍應正常顯示參數錯誤提示。
   * **西區（WEST）**：社長即時交鋒聊天室（顯示系統事件紀錄與玩家即時文字對話，支援按下 Enter 發送）。

---

## 七、 多執行緒效能測試（Benchmark）與驗證計畫

### 1. 確定性三流 RNG 與迴圈外提最佳化
* **三條獨立隨機數流**：使用 Java 17+ `RandomGeneratorFactory.of("L64X128MixRandom")` 搭配 64-bit Stafford Mix13 雜湊函數衍生種子，避免多執行緒共用單一 `java.util.Random` 實例時產生的 `AtomicLong` CAS 競爭瓶頸。為確保跨實作 Bit-Exact 一致性，固定採用以下常數與實作：

```java
static final long K1 = 0x9E3779B97F4A7C15L;
static final long K2 = 0xBF58476D1CE4E5B9L;
static final long K3 = 0x94D049BB133111EBL;

static long mix64(long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
}

static long seed(long gameId, long round, long streamId) {
    return mix64(gameId * K1 ^ round * K2 ^ streamId * K3);
}
```

  `streamId` 配置：
  1. 輿情事件流：`streamId = 1001L`
  2. 共同衝擊流 $Z_i^{(t)}$：`streamId = 1002L`
  3. 16 個切片工作流：`streamId = chunkId`（`chunkId` $\in [0, 15]$）
* **迴圈外提（Loop Hoisting）與無鎖歸約**：在進入 100 萬次粉絲迴圈前，於主執行緒預先計算 `baseU[3][11]`、`sys[11]` 與 `revMult[11]`，將原本內層迴圈中的 1,100 萬次 `Math.log` 降至 33 次。各平行工作執行緒將結果寫入獨立索引的 `double[16][11]` 營收陣列與 `double[16][11]` 期望人數陣列（嚴禁使用 `.parallel().reduce()` 或 `DoubleStream.sum()`），最後由主執行緒依 `c = 0 -> 15` 固定順序迴圈加總，確保同一 JVM 內單／多執行緒輸出滿足 `Arrays.equals` 嚴格位元一致。

### 2. 嚴謹基準測試實驗設計
* **執行緒池與環境控制**：伺服器啟動時支援命令列參數 `--cores=N`（預設為 `Runtime.getRuntime().availableProcessors()`），明確建立 `new ForkJoinPool(cores)` 並透過 `pool.submit(...).get()` 執行；報告中同時記錄 CPU 型號、實體核心數 $p_{\text{phys}}$、邏輯執行緒數 `cores`、JDK 版本與 `-Xmx` 設定。
* **粉絲數宣告與覆寫機制**：`GameConfig.DEFAULT_NUM_FANS` 宣告為 `public static final int = 1_000_000`（即時多人對戰固定採用此值）；離線測試工具 `BenchmarkRunner` 支援命令列參數 `--fans=N` 覆寫執行時規模（透過建構子傳入 `SimulationEngine(int fanCount)`），**不影響即時對戰模式**。
* **BenchmarkRunner 輸出格式**：執行完畢後同時於終端機印出格式化 **Markdown 摘要表格**，並匯出 **CSV 原始數據檔**（欄位：`fans,mode,round,isWarmup,computeMs,exitRate`；其中 `mode` 欄位：`0` = 單執行緒、`1` = 多執行緒，`exitRate` 為該回合依三族群佔比 $20\% / 50\% / 30\%$ 計算之加權平均退出率，非累計值），方便直接繪圖與撰寫期末報告。
* **JIT 暖機與統計指標**：每組規模先執行 **5 回合 JIT 暖機丟棄不計**，再連續量測 **15 回合**，記錄**中位數（Median）與四分位距（IQR）**，並分別計算執行緒池平行效率 $E_{\text{pool}} = \text{Speedup} / \text{cores}$ 與實體核心平行效率 $E_{\text{phys}} = \text{Speedup} / p_{\text{phys}}$。若 `cores > p_phys`，因超線程（Hyper-Threading / SMT）可能帶來額外吞吐量增益，**$E_{\text{phys}}$ 數值大於 $1$ 屬合理物理現象**，於實驗分析中需明確說明此點，不視為測量錯誤。
* **規模分工**：即時多人連線對戰固定採用 **1,000,000 名粉絲**（目標結算時間 $< 1\text{ 秒}$，2026-12-17 實測單執行緒中位數 538.16ms 達標，見下表）；**5,000,000 名粉絲**獨立作為「離線壓力測試模式」。

| 模擬粉絲規模 (`NUM_FANS`) | 單執行緒中位數耗時 ($T_1$) | 多執行緒中位數耗時 ($T_p$) | 加速比 ($\text{Speedup}$) | 平行效率 ($E_{\text{pool}} / E_{\text{phys}}$) | 單次廣播總幀長 |
| :---: | :---: | :---: | :---: | :---: | :---: |
| **100,000 人** *(小型測試)* | 54.52 ms | 23.04 ms | 2.37x | 59.2% | 154 Bytes |
| **1,000,000 人** *(即時對戰)* | 538.16 ms | 407.81 ms | 1.32x | 33.0% | 154 Bytes |
| **5,000,000 人** *(離線壓測)* | 2,697.73 ms | 2,027.92 ms | 1.33x | 33.2% | 154 Bytes |

> **效能實測條件（2026-12-17）**：暖機 5 回合丟棄、量測 15 回合取中位數；本機 Linux、4 邏輯執行緒（`cores = 4`）、CPU 配額受限之虛擬機，平行效率以 $E_{\text{pool}} = \text{Speedup}/4$ 計（$E_{\text{phys}}$ 以 cores 代入同值）。CPU 受限使加速比偏低，桌面實體多核環境預期更高；1M 規模單執行緒中位數 538.16ms 已低於即時對戰 $< 1$ 秒目標。

### 3. 系統測試、策略支配性掃描與平衡性驗證計畫

1. **協定與防禦性單元測試**：針對 15 種封包撰寫序列化／反序列化 Round-Trip 測試。
   * **錯誤攔截測試（驗證回傳正確 `PKT_ERROR` 錯誤碼且不影響其他連線）**：模擬傳送 `payloadLen = 99999999`、`budget = Float.NaN`、非法 `strategyId`（非 `0..3`）、非法 `ecoFlag`（非 `0`/`1`）、非法 `companyId`（非 `0..10` 且非 `-1`）、11 席全滿時送 `companyId = -1`（驗證回傳 `ERR_SEAT_TAKEN` 且保留連線可換席重試，v7.16）、非法 `parallelMode`（非 `0`/`1`）、client 送 `senderCompanyId = -1` 的 `PKT_CHAT`、client 送 `senderCompanyId` 與自身 `assignedId` 不符的 `PKT_CHAT`、`playerName` 含控制字元與超長字串（`headline > 256B`、`message > 512B`、`playerName > 64B`、`reason > 256B`）、`protoVer = 0` 與 `protoVer = 2`（非 `1`）。
   * **有限值超範圍裁剪測試（驗證不觸發 `ERR_INVALID_PARAM`，驗證於 `PKT_DECISION_ACK` 回傳生效值）**：`quality > 3.0`（如 `quality = 4.0`，**驗證 clamp 後以 $\text{quality}_{\text{clamped}} = 3.0$（初始值）計算原始總成本，若超支則進一步觸發資金防呆裁剪得到 $\text{quality}_{\text{effective}}$，並於 `PKT_DECISION_ACK` 回傳 $\text{quality}_{\text{effective}}$**）；`budget > cash`（如 `cash = 50M, budget = 60M`）或原始總成本（未套用 §3.4(2) 的 `min(cash, ...)` 前，以 $\text{quality}_{\text{clamped}}$ 計算）超過現有現金時，驗證伺服器正確觸發資金防呆裁剪下修 `budget`/$\text{quality}_{\text{clamped}}$ 得到最終生效值，並於 `PKT_DECISION_ACK` 回傳裁剪後值（`clampedQuality` 對應 $\text{quality}_{\text{effective}}$）。

> **v7.12 修訂說明（M1）**：於 §7.3 第 1 項 `quality > 3.0` 測試案例更新為明確驗證 $\text{quality}_{\text{clamped}} = 3.0$（初始值）計算原始總成本，超支時觸發資金防呆裁剪得到 $\text{quality}_{\text{effective}}$ 並於 `PKT_DECISION_ACK` 回傳。

2. **數值一致性驗證（Strict Bit-Exact Assertion）**：在相同 `gameId` 與 `round` 下，斷言同一 JVM 內 `simulateSingleThread()` 與 `simulateParallel()` 產出的 11 社營收與期望人數陣列滿足 `Arrays.equals` 嚴格相等。
3. **確定性策略支配性掃描（Strategy Dominance Scan）**：
   * **掃描協定**：關閉共同衝擊 $Z_i^{(t)}$ 與輿情事件；11 席全部同質化（關閉被動加成）以隔離預算效應；10 席固定 `budget = 37.0M`, `quality = 1.5`, `strategyId = (round + i) % 4`；第 11 席代入待測策略並跑滿 12 回合（含現金回饋與忠誠慣性）。測試集為 `{每回合休團, 零投入最低品質, 基準AI(37M), 積極投入(52M), 固定75M, 每回合All-in}`，外加 `budget = 0 ~ 100M` 步進 `4M` 的連續掃描以求 argmax。
   * **閉式期望值計算**：關閉雜訊後同族群粉絲完全同質，每次結算可直接由 $3 \times 11$ 閉式期望值精確求得（$O(33)$，無需蒙地卡羅），掃描可在毫秒級完成：
$$\text{rev}_i = \text{BASE\_REV} + \sum_{g=0}^{2} n_g\,\bar{s}_g\,P_{g,i}\,(1 + \text{revBonus}_i), \qquad \text{heads}_i = \sum_{g=0}^{2} n_g\,P_{g,i}$$
   * **四項驗收標準（須全部通過）**：
     1. 退化策略（每回合休團、零投入最低品質、每回合 All-in）皆非 argmax。
     2. argmax 為內點解或平台容差：令連續掃描（$b = 0,4,\ldots,100\text{M}$）期末股價最大值為 $P^*$、argmax 為 $b^*$，平台區定義為所有滿足 $P(b) \ge 0.995P^*$（最高值 0.5% 內）的掃描點。本項通過若且唯若：(a) $0 < b^* < 100\text{M}$（內點解）；或 (b) $b^*$ 落在邊界（$0$ 或 $100\text{M}$），但平台區涵蓋至少一個內點掃描點（$0 < b < 100\text{M}$），且邊界值 $P^*$ 不超過平台內點最高值 $\max_{0<b<100,\ P(b)\ge0.995P^*} P(b)$ 的 0.5%（即 $P^* \le 1.005 \times$ 平台內點最高值）。（v7.13 修訂理由：校準後 84–100M 為平台，實測 84M→124.51、88M→124.77、92M→124.74、96M→124.50、100M→124.80，argmax 以 0.03 之差落在邊界，平台內點最高 88M→124.77，邊界僅超出 0.020%；以平台容差判定可避免把實質平坦曲線誤判為邊界支配，同時仍拒絕邊界值顯著高於內點的真雪球。）
     3. 休團與零投入最低品質之期末股價低於基準 AI。
     4. 飽和檢測：任一席次不得連續 $\ge 3$ 回合 `rate` 頂在 $\pm 25\%$；並回報 `profitDev` 飽和率（觸及 $\pm 2.0$ 的回合占比），應 $< 5\%$。
     *（註：argmax 領先被動基準 AI 的幅度視為「技術差」而非失衡，建議參考門檻放寬至 $50\%$，失衡判定仍以上述四項標準為準。另單回合分析上，$R'(b) = 1$ 的下降段交點約 `46M` 屬自身淨利之局部極大，自身絕對淨利全域最大則在 `b = 0`，而v7.0 參考模型中 12 回合股價成長 argmax 約落於 `68M`；v7.13 校準後實測為 84–100M 平台（見下表）。）*
   * **數據表（v7.13／v7.14／v7.15 欄為 2026-12-17 `BenchmarkRunner --quick` Java 實測，閉式期望值；v6.0／v7.0 欄保留對照。v7.14 同步修正閉式同質化成本：製作費率一律 1.0，CUBE 成本減免不再滲入同質化掃描，故 v7.14 欄與 v7.13 欄小幅差異來自此修正而非被動校準；v7.15 保底全場平均掛鉤下單一偏離者拉不動全場平均，保底恆全額，支配性六值與 argmax 與 v7.14 逐值相同）**：

| 第 11 席策略 | v6.0 原參數 | v7.0 校準後（參考試算） | v7.13 校準後（2026-12-17 實測） | v7.14（2026-12-17 實測） | v7.15 保底掛鉤（2026-12-17 實測） |
| :--- | :---: | :---: | :---: |
| 每回合休團 | 67.1 | 91.6 | 92.4 | 92.7 | 92.7 |
| 零投入最低品質 | 164.5（勝過基準，違規） | 92.4 | 93.0 | 93.3 | 93.3 |
| 基準 AI（37M） | 111.5 | 97.4 | 97.1 | 97.4 | 97.4 |
| 積極投入（52M） | 227.0 | 99.5 | 104.4 | 104.9 | 104.9 |
| 固定 75M | 1075.1 | 131.6 | 121.5 | 122.8 | 122.8 |
| 每回合 All-in | 1094.1 | 119.3 | 124.5 | 126.3 | 126.3 |
| 連續掃描 argmax | 80M $\rightarrow$ 1111.5 | 68M $\rightarrow$ 133.2（$+37\%$） | 100M $\rightarrow$ 124.8（84–100M 平台，內點最高 88M $\rightarrow$ 124.77，平台容差通過） | 100M $\rightarrow$ 126.5（84–100M 平台，內點最高 92M $\rightarrow$ 126.44，邊界超出 0.082%，平台容差通過） | 100M $\rightarrow$ 126.5（與 v7.14 逐值相同，平台容差通過） |

   * **v7.13 四項驗收實測（2026-12-17）**：(1) 退化策略皆非 argmax，通過；(2) 平台容差，通過（平台 84–100M，邊界超出內點最高 0.020% ≤ 0.5%）；(3) 休團 92.4、零投入 93.0 皆低於基準 AI 97.1，通過；(4) `profitDev` 飽和率 0.00%、rate 頂帽最長連續 0 回合，通過。**v7.14 四項驗收實測（2026-12-17）**：(1) 通過；(2) 平台容差，通過（平台 84–100M，內點最高 92M→126.44，邊界超出 0.082% ≤ 0.5%）；(3) 休團 92.7、零投入 93.3 皆低於基準 AI 97.4，通過；(4) 飽和率 0.00%、頂帽最長連續 0 回合，通過。**v7.15 四項驗收實測（2026-12-17）**：與 v7.14 逐值相同，四項全過（保底掛鉤不影響單一偏離者情境）。

4. **全員對稱策略對照**：回報 11 席全員採用同一策略的平均期末股價，確認互燒兩敗、集體怠惰不再最優。v6.0 原參數參考試算為：全員基準 AI `114.4` ／ 全員零投入 `291.4` ／ 全員固定 75M `45.2` ／ 全員 All-in `43.7`。v7.13 校準後 2026-12-17 `BenchmarkRunner` 實測為：全員基準 AI `98.7` ／ 全員零投入 `106.0` ／ 全員固定 75M `65.5` ／ 全員 All-in `64.3`；v7.14（同質化成本修正後）實測為：全員基準 AI `98.5` ／ 全員零投入 `106.0` ／ 全員固定 75M `65.5` ／ 全員 All-in `64.3`。**v7.15 保底全場平均掛鉤實測（2026-12-17）**：全員基準 AI `98.5` ／ 全員零投入 `85.8` ／ 全員固定 75M `65.5` ／ 全員 All-in `64.3`。集體怠惰已不再最優（零投入由高於基準 7.5 翻為低於基準 12.7），其餘三值不變。**殘留揭露**：全員中等投入（如全員預算 10M）對稱股價仍高於全員基準，屬囚徒困境結構（集體最適低於個人最適），排名制下個人誘因方向正確，不另行處理（見 §3.1）。
5. **1,000 局 AI 自對弈平衡性掃描**：於離線模式以 `100,000` 粉絲規模連續模擬 1,000 局（`gameId = 1..1000`）。粉絲池（`FAN_POOL_SEED = 20261216L`）跨局固定不變，但每局的 RNG 流種子皆含 `gameId`（透過 `seed(gameId, round, streamId)` 衍生），故每局的輿情事件、共同衝擊與個體雜訊皆不同，確保統計獨立性。以**平均最終股價與平均名次**作為主要失衡指標，**奪冠勝率**為輔（因勝率屬 0/1 變數，1,000 局下標準誤約 $0.9\%$，對約 $10\%$ 級距的被動差異檢定力不足；輔助目標為收斂於 $9\% \pm 3\%$）。**v7.14 實測（2026-12-17，`BenchmarkRunner --balance-games=1000`，100,000 粉絲，校準前後各跑滿 1,000 局）**：

| 公司 | 校準前均價／名次／勝率 | 校準後均價／名次／勝率 |
| :--- | :---: | :---: |
| HYBE-X Capital | 106.1／5.68／4.2% | 106.7／5.93／9.7% |
| SM-Lab Studio | 103.3／6.04／3.5% | 108.7／5.74／10.4% |
| JYP-Star Nation | 90.2／7.66／1.0% | 106.8／5.87／5.9% |
| YG-Black Vault | 141.1／3.12／27.5% | 105.2／6.31／9.1% |
| Kakao-Melon Ent. | 104.5／5.92／4.0% | 107.6／5.91／8.9% |
| CJ-Mnet ENM | 162.2／2.96／48.6% | 103.4／6.62／8.8% |
| CUBE-CubeX Ent. | 82.3／8.69／0.4% | 107.3／5.80／8.3% |
| FNC-BandLive Ent. | 100.8／6.30／3.1% | 105.9／6.11／8.8% |
| Blitzway Studios | 103.6／6.02／3.3% | 106.7／5.99／9.1% |
| RBW-VocalHaus Ent. | 95.6／6.93／1.5% | 106.8／5.96／9.1% |
| Fantagio-VisualStar | 97.8／6.69／2.9% | 108.8／5.77／11.9% |

校準後平均名次差 5.73 → 0.88（5.74～6.62）、平均股價差 79.9 → 5.4（103.4～108.8）、勝率 5.9%～11.9%（輔助目標 9% ± 3%：JYP-Star 5.9% 略低於下限 6%，其餘 10 社皆在區間內）。**v7.15 保底掛鉤複測（2026-12-17，1,000 局）**：11 社均價／平均名次／勝率與 v7.14 校準後逐值相同（AI 自對弈全場平均投入約 41M 恆超過門檻 30M，保底恆全額），被動平衡不變。
6. **多人連線與故障復原壓力測試**：於本機同時開啟 11 個 JavaFX Client 視窗進行全滿員對戰，並測試中途強制關閉房主視窗與拔除網路（模擬 `SoTimeout` 逾時），驗證房主權限自動移交與 AI 無縫接管機制。
7. **模擬結算失敗復原與模式切換保留測試（注入例外）**：於測試樁中向 `SimulationEngine.simulate()` 注入 `RuntimeException` 與模擬超時（`Thread.sleep(11_000)`），驗證伺服器能正確廣播 `PKT_ERROR(ERR_SIMULATION_FAILED)`、強制將狀態重置為 `DECIDING`、確認 `Round` 正確遞增 `1` 且無重試、各公司現金、股價與 `cumRev` 皆維持結算前快照、玩家可正常提交下一回合決策且不卡死在 `SIMULATING`；同時驗證若房主先前已發送 `PKT_MODE_SWITCH`，於 `ERR_SIMULATION_FAILED` 跳過後的下一回合 `PKT_ROUND_START` 該算力模式仍正確生效；另驗證 Round 12 發生 `ERR_SIMULATION_FAILED` 後，`Round` 遞增為 `13` 並正確觸發 `PKT_GAME_OVER`（不進入 Round 13 決策，且不廣播 `PKT_ROUND_START`），與 §2.3 及 §4.1 狀態機圖完全一致。
8. **伺服器優雅關閉測試**：於對戰進行中在伺服器主控台輸入 `shutdown`，驗證所有在線 Client 均收到 `PKT_ERROR(ERR_SERVER_SHUTDOWN)` 並安全斷線、伺服器 JVM 內無殘留之非守護執行緒（`ForkJoinPool` 與排程器皆已完全終止）。

---

## 八、 開發時程、團隊分工與部署指令

### 1. 四週開發里程碑與分工規劃

| 開發階段 | 時程 | 核心交付項目 | 負責人 | 驗收標準 |
| :--- | :---: | :--- | :---: | :--- |
| **第一階段** | 第 1 週 | `Protocol` 幀讀寫工具、`MarketServer` 與雙向心跳 | *組員 A* | 支援 11 視窗連線、原子搶位、聊天室廣播與斷線 AI 接管 |
| **第二階段** | 第 2 週 | `MarketState` 四階段狀態機與 `SimulationEngine` | *組員 B* | 完成三流 RNG、迴圈外提最佳化、Bit-Exact 驗證與外部選項模型 |
| **第三階段** | 第 3 週 | `WarRoomApp` 雙畫面 JavaFX GUI 與動態排行榜 | *組員 C* | 完成 `3×4` 大廳、焦點凸顯股價走勢圖、動態 `TableView` 與新聞跑馬燈 |
| **第四階段** | 第 4 週 | `BenchmarkRunner` 數據蒐集、支配性掃描與簡報製作 | *全體組員* | 產出三組規模效能對照表、策略支配性掃描表與 11 視窗壓測 Demo 影片 |

### 2. 編譯與執行部署指令（JDK 17+）

* **命令列參數預設值**：
  * `MarketServer`：`--port` 預設 `8888`；`--cores` 預設 `Runtime.getRuntime().availableProcessors()`。
  * `BenchmarkRunner`：`--cores` 預設 `Runtime.getRuntime().availableProcessors()`；`--fans` 預設 `GameConfig.DEFAULT_NUM_FANS`（`1,000,000`），僅供離線模式覆寫測試規模，輸出 Markdown 表格與 CSV 檔。

#### Linux / macOS（Bash）
```bash
# GUI 需要 JavaFX 21：設定 JAVAFX_HOME（OpenJFX SDK）或改用 Maven（mvn javafx:run）
export JAVAFX_HOME=/path/to/javafx-sdk-21
./build.sh
java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer --port=8888 --cores=8
./run-client.sh            # 可加 --host=IP --port=N --name=暱稱 --join=公司ID|-1
java -Xmx2G -cp out com.idolmarketmaker.server.BenchmarkRunner --cores=8 --fans=1000000
./test.sh                  # 無 JavaFX 時仍完整跑測試（僅略過 GUI 編譯並明示）
```

#### Windows（CMD 命令提示字元，建議 Maven）
```cmd
mvn javafx:run
java -Xmx1G -cp target\classes com.idolmarketmaker.server.MarketServer --port=8888 --cores=8
```
手動方式：下載 OpenJFX SDK 21 後
```cmd
set JAVAFX_HOME=C:\path\to\javafx-sdk-21
if not exist out mkdir out
dir /s /b src\main\java\*.java > sources.txt
javac -encoding UTF-8 --module-path %JAVAFX_HOME%\lib --add-modules javafx.controls -d out @sources.txt
copy src\main\resources\warroom.css out\
java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer --port=8888 --cores=8
java --module-path %JAVAFX_HOME%\lib --add-modules javafx.controls -cp out com.idolmarketmaker.client.WarRoomApp
java -Xmx2G -cp out com.idolmarketmaker.server.BenchmarkRunner --cores=8 --fans=1000000
```

#### Windows（PowerShell，建議 Maven）
```powershell
mvn javafx:run
```

### 3. 【待實測清單】（需由 `BenchmarkRunner` 執行後填入）

1. **測試硬體與 JVM 環境參數（2026-12-25 補填）**：量測於雲端 Linux 虛擬機（非桌面實機，CPU 配額受限）：宿主 CPU 型號 AMD EPYC 9D25 126-Core Processor、VM 可見邏輯執行緒 `cores = 4`（實體核心數 $p_{\text{phys}}$ 無法由 VM 內可靠取得，不臆測）、記憶體約 8 GB、JDK Temurin 17.0.21.1+2、量測指令 `-Xmx2G`、OS Linux x86_64（kernel 7.0.0-58-generic）。效能數字受配額影響，不代表桌面實機。
2. **三組粉絲規模效能基準表（§7.2）**：已於 2026-12-17 實測填入 §7.2（暖機 5 回合、量測 15 回合中位數；本機 4 邏輯執行緒、CPU 配額受限）：100,000 人單 54.52ms／多 23.04ms（2.37x）、1,000,000 人單 538.16ms／多 407.81ms（1.32x）、5,000,000 人單 2,697.73ms／多 2,027.92ms（1.33x）。
3. **實際含被動 11 社基準 AI 經濟指標（§3.1，2026-12-25 補填）**：方法為 11 社全基準 AI 自對弈 30 局 × 12 回合（gameId 1–30、1,000,000 粉絲、事件與被動全開、平行模擬，經 `MarketState` 正式結算路徑）。實測：平均退出率 **6.20%**、單回合產業總營收（含 `revBonus` 與保底）平均 **470.41M**、單社單回合平均淨利 **+2.47M**、12 回合後單社平均現金 **129.60M**（初始 100M）。
4. **策略支配性掃描實測結果（§7.3）**：已於 2026-12-17 以 v7.13 常數實測填入 §7.3 數據表（休團 92.4、零投入 93.0、基準 97.1、52M 104.4、75M 121.5、All-in 124.5、argmax 100M→124.8 平台容差通過、飽和率 0.00%）；v7.14 同日複測（休團 92.7、零投入 93.3、基準 97.4、52M 104.9、75M 122.8、All-in 126.3、argmax 100M→126.5 平台容差通過、飽和率 0.00%），四項驗收全過；v7.15 保底掛鉤同日複測與 v7.14 逐值相同。
5. **校準後全員對稱策略對照（§7.3）**：已於 2026-12-17 實測（v7.14：基準 98.5、零投入 106.0、75M 65.5、All-in 64.3）；v7.15 保底全場平均掛鉤後零投入降至 85.8，集體怠惰不再最優（見 §7.3 第 4 項），中等投入囚徒困境為殘留揭露。
6. **1,000 局 AI 自對弈平衡性掃描（§7.3）**：已於 2026-12-17 執行校準前後各 1,000 局（100,000 粉絲）並填入 §7.3 第 5 項；校準後平均名次差 0.88、勝率 5.9%～11.9%。v7.15 保底掛鉤同日複跑 1,000 局，結果與 v7.14 逐值相同。
7. **功能與壓力驗證紀錄**：14 種封包 Round-Trip 單元測試通過結果、惡意輸入攔截紀錄、**`quality > 3.0` clamp 驗證紀錄（含先 clamp 至 `3.0` 得到 $\text{quality}_{\text{clamped}}$、以 $\text{quality}_{\text{clamped}}$ 計算原始總成本、超支時觸發資金防呆裁剪得到 $\text{quality}_{\text{effective}}$ 並於 `PKT_DECISION_ACK` 回傳 $\text{quality}_{\text{effective}}$ 之驗證）**、**`quality_clamped` $\rightarrow$ `quality_effective` 的語義驗證紀錄（確認在 `quality > 3.0` 且超支的情境下，伺服器正確區分「clamp 後的初始值 `quality_clamped`」與「資金防呆裁剪後的最終生效值 `quality_effective`」，並於 `PKT_DECISION_ACK` 正確回傳 `quality_effective`）**、`budget > cash`（及原始總成本超支）資金防呆裁剪驗證紀錄、`queuedForNext = true` 時「伺服器已裁剪」提示與「（下一回合生效）」標註驗證紀錄、`companyId = -1` 滿席錯誤處理驗證紀錄、同 JVM 內 `Arrays.equals` Bit-Exact 斷言結果、模擬結算失敗復原紀錄、`ERR_SIMULATION_FAILED` 跳過後 `PKT_MODE_SWITCH` 生效驗證紀錄、Round 12 失敗跳過觸發 `GAME_OVER` 驗證紀錄、伺服器 `shutdown` 優雅關閉紀錄，以及本機 11 視窗滿員連線與房主斷線轉移實測紀錄。

> **v7.12 修訂說明（M1、S2）**：於待實測清單第 7 項更新 `quality > 3.0` clamp 驗證紀錄細項，並補充 `quality_clamped` $\rightarrow$ `quality_effective` 之語義驗證紀錄。

---

## 九、 v7.1 修訂摘要表（含 v7.2 定案標註）

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **M1** | 定義 `PKT_ERROR` 的 `errorCode` 枚舉與 Client 建議行為 | 已修訂 | §5.1、§5.2 | 無衝突，於 §5.1 新增常數定義表（1～7） |
| **M2** | 明確 `ecoFlag = 1` 時 `PKT_DECISION` 欄位處理與 ACK 歸零 | 已修訂 | §5.2 | 已於 v7.2 M2 進一步定案為客戶端統一送 `0.0f`、伺服器端防禦性歸零（與 §10 M2 一致） |
| **M3** | 釐清 CJ-Mnet `shock_2` 與 $1.35\times$ 互動並加上 `[-1.5, +1.5]` clamp | 已修訂 | §3.2、§3.4(2) | §3.2 原寫 CJ 均衡增益 `≈ +12%`，因加入 clamp 微調註記為 `≈ +11% ~ +12%（待實測）` |
| **M4** | 新局保留真人連線但清空席次，不自動保留原席次 | 已修訂 | §2.3 | 無衝突，補充不保留原因 |
| **M5** | 結算失敗 `try-catch`／`10,000ms` 逾時復原與測試項 | 已修訂 | §2.3、§7.3、§8.3 | 已於 v7.2 M1 定案為強制重置 `DECIDING`、`Round` 遞增 `1` 且不重試（與 §10 M1 一致） |
| **S1** | `PKT_CHAT` per-connection 限頻超標丟棄並回傳 `ERR_RATE_LIMITED` | 已修訂 | §5.2 | 無衝突 |
| **S2** | `PKT_DECISION` per-connection 每秒最多 10 次限頻 | 已修訂 | §5.2 | 無衝突 |
| **S3** | `PKT_GAME_OVER` 第四順位 tie-breaker（`companyId` 升序） | 已修訂 | §2.3 | 無衝突 |
| **S4** | 統一 modified UTF-8 編碼與各字串欄位上限（256B / 512B / 64B） | 已修訂 | §5.1、§5.2 | 原 §5.1 統一寫所有 UTF `≤ 512B`；已收緊細分為各欄位上限，仍相容 `payloadLen ≤ 8192B` |
| **S5** | `BenchmarkRunner` 輸出 Markdown + CSV 與 `--fans=N` 覆寫 | 已修訂 | §7.2、§8.2 | 原 `GameConfig.NUM_FANS` 未區分常數與覆寫；拆為 `DEFAULT_NUM_FANS`（`static final`）與建構子參數 |
| **S6** | 明確 `PKT_JOIN_RESULT` 的 `activeMode` 語義與生效時機 | 已修訂 | §5.2 | 無衝突 |
| **S7** | `PKT_HEARTBEAT` 回覆不經 `invokeLater` 直接於監聽執行緒處理 | 已修訂 | §2.1、§5.1 | 無衝突 |
| **S8** | 明確 `PKT_JOIN` 中 `synchronized` 最小範圍（I/O 寫出在鎖外） | 已修訂 | §5.2 | 無衝突 |
| **S9** | 補充玩家斷線重連視為新玩家、不恢復原席次 | 已修訂 | §2.3、§5.2 | 無衝突 |
| **S10** | 補充伺服器主控台 `shutdown` 優雅關閉流程與測試項 | 已修訂 | §2.1、§7.3、§8.3 | 無衝突 |
| **S11** | 明確 `NaN`/`Infinity` 檢核僅套用於 `PKT_DECISION` | 已修訂 | §5.1 | 無衝突 |
| **S12** | 明確 `PKT_JOIN` 版本不符回傳 `ERR_VERSION_MISMATCH` 且不建 Session | 已修訂 | §5.2 | 無衝突，於 `ClientSession` 建立前直接寫出關閉 |
| **S13** | 明確 `priceHistory` 列索引語義（最大 `historyLen = 13`） | 已修訂 | §5.2 | 無衝突 |
| **S14** | 明確 `playerName` 字元集限制（拒絕控制字元） | 已修訂 | §5.1、§5.2 | 無衝突 |
| **S15** | 明確 `MarketServer` 命令列參數預設值（`--port=8888`, `--cores`） | 已修訂 | §8.2 | 無衝突 |
| **S16** | 明確 `PKT_MARKET_TICK` 的 `fanCount` 欄位用途 | 已修訂 | §5.2、§6 | 無衝突 |
| **S17** | 補充前 5 回合 JIT 暖機 `computeMs` 顯示「暖機中」 | 已修訂 | §6 | 無衝突 |
| **S18** | 補充 `cores > p_phys` 時因超線程導致 $E_{\text{phys}} > 1$ 之說明 | 已修訂 | §7.2 | 無衝突 |

---

## 十、 v7.2 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **M1** | 定案 `ERR_SIMULATION_FAILED` 單一流程（不重試、`Round` 遞增 `1`、重置 `DECIDING`） | 已修訂 | §2.3、§7.3、§9 | 移除 v7.1 之「或重試一次」互斥敘述，封包長度不變 |
| **M2** | 定案 `ecoFlag = 1` 時客戶端統一送 `0.0f`、伺服器防禦性歸零 | 已修訂 | §5.2、§9 | 移除 v7.1 之「或」未定案字樣，封包長度不變 |
| **S1** | 明確新局開始 `hostCompanyId = -1`，首位 `PKT_JOIN` 者成為新房主 | 已修訂 | §2.3、§5.2 | 無衝突 |
| **S2** | 明確 `PKT_JOIN` 版本不符走無 Session 例外同步寫出路徑並關 Socket | 已修訂 | §5.2 | 無衝突 |
| **S3** | 明確 `PKT_JOIN_RESULT` 的 `activeMode` 恆為最近一次 `PKT_ROUND_START` 生效模式 | 已修訂 | §5.2 | 無衝突 |
| **S4** | 休團時客戶端忽略 `PKT_DECISION_ACK` 歸零裁剪提示 | 已修訂 | §6 | 無衝突 |
| **S5** | 客戶端滑桿拖動實作 `200 ms` debounce 避免觸發限頻 | 已修訂 | §6 | 無衝突 |
| **S6** | 新局清空時 `PKT_LOBBY_STATE` 的 `playerNames[i]` 填 `""` 而非 `null` | 已修訂 | §5.2 | 無衝突 |
| **S7** | 明確 `PKT_PLAYER_LEFT` 之 `newHostId` 於非房主／房主斷線時的數值 | 已修訂 | §2.3、§5.2 | 無衝突 |
| **S8** | 明確 `BenchmarkRunner` CSV 的 `exitRate` 為單回合加權平均退出率 | 已修訂 | §7.2 | 無衝突 |
| **S9** | 客戶端顯示 `computeMs` 時標註 `[單核]`／`[多核]` 模式 | 已修訂 | §6 | 無衝突 |
| **S10** | 補充 1,000 局自對弈粉絲池固定但 RNG 種子含 `gameId` 確保獨立性 | 已修訂 | §7.3 | 無衝突 |
| **S11** | 補充 `ERR_SIMULATION_FAILED` 後 `Round` 遞增 `1` 與無重試驗證項 | 已修訂 | §7.3 | 無衝突 |

---

## 十一、 v7.3 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | §9 標題改為「v7.1 修訂摘要表（含 v7.2 定案標註）」並核對 M2、M5 一致性 | 已修訂 | §9 | 無衝突 |
| **S2** | 明確結算失敗復原時 `cumRev` 亦維持結算前快照並更新測試項 | 已修訂 | §2.3、§7.3 | 無衝突 |
| **S3** | 明確 `ERR_SIMULATION_FAILED` 跳過後 `PKT_MODE_SWITCH` 仍於下一回合生效並補測試項 | 已修訂 | §5.2、§7.3 | 無衝突 |
| **S4** | 明確休團忽略裁剪提示僅限 `PKT_DECISION_ACK`，不影響 `ERR_INVALID_PARAM` 顯示 | 已修訂 | §6 | 無衝突 |
| **S5** | 明確 debounce 涵蓋滑桿、按鈕與策略切換，明確點擊提交可略過但受每秒 10 次上限保護 | 已修訂 | §6 | 無衝突 |
| **S6** | 明確 `BenchmarkRunner` CSV 的 `mode` 欄位值域（`0`=單執行緒、`1`=多執行緒） | 已修訂 | §7.2 | 無衝突 |
| **S7** | 明確 `strategyId`（`0..3`）與 `parallelMode`（`0`/`1`）合法值域及越界回傳 `ERR_INVALID_PARAM` | 已修訂 | §5.1、§5.2、§7.3 | 無衝突 |
| **S8** | 明確 `PKT_ERROR` 的 `reason` 欄位編碼後長度上限 $\le 256\text{ B}$ | 已修訂 | §5.1、§5.2、§7.3 | 無衝突 |
| **S9** | 於待實測清單第 7 項補充 `ERR_SIMULATION_FAILED` 跳過後 `PKT_MODE_SWITCH` 生效驗證紀錄 | 已修訂 | §8.3 | 無衝突 |

---

## 十二、 v7.4 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 明確 Round 12 發生 `ERR_SIMULATION_FAILED` 後 `Round` 遞增為 `13` 並直接進入 `GAME_OVER`（不進行 Round 13 決策），並補齊測試與驗證紀錄 | 已修訂 | §2.3、§7.3、§8.3 | 無衝突 |
| **S2** | 於 §3.4(3) `cumRev` 更新公式後標註 `ERR_SIMULATION_FAILED` 跳過特例 | 已修訂 | §3.4(3) | 無衝突，與 §2.3 第 (d) 點完全一致 |
| **S3** | 明確 `PKT_DECISION` 的 `ecoFlag` 合法值域為 `0`/`1`（越界回傳 `ERR_INVALID_PARAM`）並補測試案例 | 已修訂 | §5.1、§5.2、§7.3 | 無衝突 |
| **S4** | 明確 `PKT_JOIN` 的 `companyId` 合法值域（`0..10` 與隨機分配 `-1`），補充大廳隨機快捷卡實作與測試案例 | 已修訂 | §5.1、§5.2、§6、§7.3 | 無衝突 |
| **S5** | 明確 `PKT_CHAT` 的 `senderCompanyId = -1` 僅限伺服器發送系統公告（client 冒用回傳 `ERR_INVALID_PARAM` 並丟棄）並補測試案例 | 已修訂 | §5.1、§5.2、§7.3 | 無衝突 |

---

## 十三、 v7.5 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 更新狀態機圖反映 Round 12 發生 `ERR_SIMULATION_FAILED` 直跳 `GAME_OVER` 與 `Round < 12` 重置 `DECIDING`（`Round + 1`） | 已修訂 | §2.3、§4.1、§7.3、§8.3 | 原指令提及「§2.3 的 Mermaid 狀態機圖（`flowchart LR`）」，實際企劃書中 §2.3 為 ASCII 狀態機圖，而含 `D4`/`D5` 的 Mermaid `flowchart LR` 位於 §4.1；故於 §4.1 Mermaid 圖補入異常分支，並於 §2.3 與 §4.1 圖下方同步補註說明 |
| **S2** | 明確 `companyId = -1` 但 11 席全滿時回傳 `PKT_ERROR(ERR_SEAT_TAKEN)` 且不建立 `ClientSession`，並補齊測試與驗證紀錄 | 已修訂 | §5.1、§5.2、§7.3、§8.3 | 無衝突 |
| **S3** | 明確 client 送 `PKT_CHAT` 時 `senderCompanyId` 必須等於該連線 `assignedId`，否則回傳 `ERR_INVALID_PARAM` 並丟棄 | 已修訂 | §5.1、§5.2、§7.3 | 無衝突 |
| **S4** | 明確 `Protocol.java` 定義 `PROTOCOL_VERSION = 1` 常數，`protoVer != 1` 回傳 `ERR_VERSION_MISMATCH` 並補測試案例 | 已修訂 | §2.2、§5.1、§5.2、§7.3 | 無衝突 |
| **S5** | 明確 `PKT_MARKET_TICK` 的 `activeMode` 值域為 `0`（單執行緒）或 `1`（多執行緒） | 已修訂 | §5.2 | 無衝突，§5.1 `ERR_INVALID_PARAM` 已含非法模式值 |
| **S6** | 明確 `PKT_JOIN_RESULT` 的 `fanCount` 在即時對戰恆為 `1,000,000`，供 client 顯示模擬規模 | 已修訂 | §5.2 | 無衝突 |

---

## 十四、 v7.6 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 於 §4.1 Mermaid `FailBranch -- "否" --> D1` 邊標註「先廣播 `PKT_ROUND_START` 通知新回合」，並於 §2.3 (c) 補齊對應文字說明 | 已修訂 | §2.3、§4.1 | 無衝突，已於 v7.7 S1 進一步調整為條件式措辭 |
| **S2** | 明確 `companyId = -1` 滿席時走無 Session 例外同步寫出路徑並立即關閉 `Socket`，並於 §7.3 第 1 項補齊驗證要求 | 已修訂 | §5.2、§7.3 | 無衝突，§5.1 `ERR_SEAT_TAKEN` 觸發條件於 v7.5 已涵蓋 |
| **S3** | 明確 `PKT_DECISION` 之 `budget`/`quality` 超範圍但有限值依規則裁剪並於 `PKT_DECISION_ACK` 回傳生效值（`NaN`/`Infinity` 回傳 `ERR_INVALID_PARAM`），並補齊測試與驗證紀錄 | 已修訂 | §5.2、§7.3、§8.3 | 無衝突；已於 v7.7 S2 進一步細分為 `quality > 3.0` UI 上限 clamp 與 `budget > cash`／總成本超支之 §3.1 資金防呆裁剪 |

---

## 十五、 v7.7 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 修正 §2.3 (c) 與圖下註解為條件式措辭，明確區分 `Round < 12` 廣播 `PKT_ROUND_START` 與 `Round == 12` 直跳 `GAME_OVER` 且不廣播 `PKT_ROUND_START` | 已修訂 | §2.3、§4.1、§7.3 | 無衝突，消除原措辭中「先廣播後判斷 Round 12」的語序歧義 |
| **S2** | 修正 §5.2 `PKT_DECISION` 裁剪語義，明確區分 `quality > 3.0` 直接 clamp 至 `3.0` 與 `budget > cash`／總成本超支之資金防呆裁剪 | 已修訂 | §5.2、§14 | 無衝突，並同步更新 §14 S3 註記 |
| **S3** | 於 §7.3 第 1 項與 §8.3 第 7 項將 `quality > 3.0` clamp 與 `budget > cash` 資金防呆裁剪分開列出獨立測試與驗證紀錄 | 已修訂 | §7.3、§8.3 | 無衝突 |
| **S4** | 修正 §5.1 `ERR_INVALID_PARAM`「越界欄位」為「非有限數值（`NaN`/`Infinity`）或結構性越界欄位（如 `payloadLen > 8192`、`historyLen > 13`、`targetCompanyId` 非 `0..10` 等）」並加表下註解排除有限值超範圍（v7.8 S4 進一步補充範例） | 已修訂 | §5.1、§7.3 | 無衝突；同時於 §7.3 第 1 項將錯誤攔截測試與有限值超範圍裁剪測試明確分列為兩個子項 |
| **S5** | 補充 §6 南區「即時預估總成本檢核標籤」於收到裁剪 ACK 時顯示「伺服器已裁剪」提示，並說明不影響休團 `ecoFlag = 1` 規則 | 已修訂 | §6 | 無衝突 |

---

## 十六、 v7.8 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 補充 §6 南區「伺服器已裁剪」提示於 `queuedForNext = true` 時標註「（下一回合生效）」，並於 §5.2 `PKT_DECISION_ACK` 明確該值屬於下一回合 | 已修訂 | §5.2、§6 | 無衝突 |
| **S2** | 簡化 §5.2 `PKT_DECISION` 資金防呆條件為「若裁剪後總成本超過現有現金（含 `budget > cash` 的特例）」 | 已修訂 | §5.2 | 無衝突，已於 v7.9 S3 進一步改寫為明確公式 |
| **S3** | 優化 §7.3 第 1 項有限值超範圍裁剪測試子項標題為「驗證不觸發 `ERR_INVALID_PARAM`」 | 已修訂 | §7.3 | 無衝突 |
| **S4** | 補充 §5.1 `ERR_INVALID_PARAM`「結構性越界欄位」範例（`historyLen > 13`、`targetCompanyId` 非 `0..10` 等） | 已修訂 | §5.1 | 無衝突 |
| **S5** | 補充 §15 S4 說明，明確錯誤攔截測試與有限值超範圍裁剪測試分列為兩個子項 | 已修訂 | §15 | 無衝突 |
| **S6** | 於 §8.3 第 7 項待實測清單補充 `queuedForNext = true` 時「伺服器已裁剪」提示與「（下一回合生效）」標註驗證紀錄 | 已修訂 | §8.3 | 無衝突 |

---

## 十七、 v7.9 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 修正 §15 S4「衝突點與解決方式」欄重複文本並精簡為分列測試子項說明，並確認與 §16 S5 一致 | 已修訂 | §15、§16 | 無衝突 |
| **S2** | 於 §15 S4「修訂項目」欄末尾加註「（v7.8 S4 進一步補充範例）」 | 已修訂 | §15 | 無衝突；取捨理由：為避免 §15 與 §16 S4 重複列出相同細節，僅於「修訂項目」欄末尾精簡加註「（v7.8 S4 進一步補充範例）」（§16 S4 保留完整範例細節），同時分列測試子項已保留於「衝突點與解決方式」欄 |
| **S3** | 將 §5.2 `PKT_DECISION` 資金防呆條件改寫為明確公式 $\text{budget} + \text{quality} \times 2.5 \times \text{costRate} \times \text{stratCostMult}$ 超過現有現金，並同步更新 §7.3 第 1 項與 §8.3 第 7 項描述 | 已修訂 | §5.2、§7.3、§8.3、§16 | 無衝突，消除「裁剪後總成本」之語義模糊，並於 §16 S2 註記已於 v7.9 S3 進一步改寫（已於 v7.10 S1 進一步明確為 $\text{quality}_{\text{clamped}}$，並於 v7.12 M1 區分 $\text{quality}_{\text{clamped}}$ 與 $\text{quality}_{\text{effective}}$） |

---

## 十八、 v7.10 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 於 §5.2 `PKT_DECISION` 明確先將 `quality` clamp 至 `3.0` 得到 $\text{quality}_{\text{clamped}}$，再以 $\text{quality}_{\text{clamped}}$ 計算原始總成本並判斷資金防呆裁剪 | 已修訂 | §5.2、§7.3、§17 | 無衝突，徹底消除 `quality` 為原始值或 clamp 後值之公式歧義（已於 v7.12 M1 進一步引入 $\text{quality}_{\text{effective}}$ 區分最終生效值） |
| **S2** | 於 §17 S2 取捨說明補充「（§16 S4 保留完整範例細節）」 | 已修訂 | §17 | 無衝突，提升跨版本修訂表可讀性 |

---

## 十九、 v7.11 修訂摘要表

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **S1** | 補充 §3.1 與 §3.4(2) 的 `quality` 措辭與註解，明確指向經 §5.2 先 clamp 至 `3.0` 後的 $\text{quality}_{\text{clamped}}$（**已於 v7.12 M1 進一步引入 $\text{quality}_{\text{effective}}$ 區分 clamp 後初始值與資金防呆裁剪後最終生效值**） | 已修訂 | §3.1、§3.4(2) | 無衝突；v7.12 M1 已解決單一符號承載兩種語義的模糊問題 |
| **S2** | 統一 §3.1、§3.4(2) 與 §5.2 的符號風格（採用方案 B） | 已修訂 | §3.1、§3.4(2)、§5.2 | 無衝突；方案 B 將公式與成本計算段落統一為 LaTeX 下標表記（v7.12 M1 延續此風格並拆分為 $\text{quality}_{\text{clamped}}$ 與 $\text{quality}_{\text{effective}}$） |
| **S3** | 於 §8.3 第 7 項補充 `quality > 3.0` clamp 驗證紀錄細項（含先 clamp 後以 $\text{quality}_{\text{clamped}}$ 計算原始總成本並判斷資金防呆裁剪；v7.12 M1 已同步更新為含 $\text{quality}_{\text{effective}}$ 回傳驗證） | 已修訂 | §8.3 | 無衝突 |
| **S4** | 於 §7.3 第 1 項 `quality > 3.0` 測試案例補充驗證 clamp 後以 $\text{quality}_{\text{clamped}} = 3.0$ 計算原始總成本並於超支時觸發資金防呆裁剪（v7.12 M1 已同步更新為驗證回傳 $\text{quality}_{\text{effective}}$） | 已修訂 | §7.3 | 無衝突 |

> **v7.12 修訂說明（M1、S1）**：同步更新 §19 S1–S4 說明，明確標註已於 v7.12 M1 進一步引入 $\text{quality}_{\text{effective}}$ 以消除語義模糊。

---

## 二十、 v7.12 修訂摘要表

* **封包位元組長度檢核**：本次修訂（M1–M2、S1–S2）未增刪任何封包欄位，§5.2 全部 14 種封包之 Payload 長度與總幀長（`ROUND_START 8/14`、`DECISION 17/23`、`DECISION_ACK 13/19`、`MODE_SWITCH 4/10`、`MARKET_TICK 148/154`、`PLAYER_LEFT 8/14`、`GAME_OVER 132/138`、`HEARTBEAT 0/6`）**皆維持不變**。

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 衝突點與解決方式 |
| :---: | :--- | :---: | :--- | :--- |
| **M1** | 引入 $\text{quality}_{\text{effective}}$ 明確區分「clamp 至 `3.0` 後的初始值 $\text{quality}_{\text{clamped}}$」與「資金防呆裁剪後的最終生效值 $\text{quality}_{\text{effective}}$」，同步更新 §3.1、§3.4(2)、§5.2、§7.3、§8.3 與 §19 | 已修訂 | §3.1、§3.4(2)、§5.2、§7.3、§8.3、§19 | 解決 v7.11 中 $\text{quality}_{\text{clamped}}$ 於 §5.2/§7.3（初始值）與 §3.4(2)（最終生效值）之間的語義矛盾 |
| **M2** | 於 §3.4(2) 成本分段函數後補充說明 `min(cash, ...)` 僅作為防禦性最終保護機制存在 | 已修訂 | §3.4(2) | 解決採用 $\text{quality}_{\text{effective}}$ 後 `min(cash, ...)` 理論上不觸發的冗餘疑義 |
| **S1** | 補充 §19 S1 措辭，標註已於 v7.12 M1 進一步引入 $\text{quality}_{\text{effective}}$ | 已修訂 | §19 | 無衝突 |
| **S2** | 於 §8.3 第 7 項補充 `quality_clamped` $\rightarrow$ `quality_effective` 之語義驗證紀錄 | 已修訂 | §8.3 | 無衝突 |

---

## 二十一、 v7.13 修訂摘要表（2026-12-17 數值校準）

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 說明 |
| :---: | :--- | :---: | :--- | :--- |
| **C1** | 宣傳預算權重 `GROUP_WB` 全體 ×0.97：[0.80, 1.50, 1.20] → [0.776, 1.455, 1.164] | 已校準 | §3.4(1)(2) | 降低高預算邊際效用 |
| **C2** | 忠誠慣性 gain 3.5 → 1.25、上限 +0.20 → +0.08（下限 −0.15 不變） | 已校準 | §3.4(2) | 消融實驗證實忠誠上限長期墊高為雪球主因；修正原回饋增益論述 |
| **C3** | 股價 `rate` cashScore 係數 0.08 → 0.04 | 已校準 | §3.4(3) | 降低現金存量二次複利 |
| **C4** | §7.3 驗收第 2 項改為「內點解或平台容差」可判定定義，`BenchmarkRunner` 同步判定並輸出平台資訊 | 已修訂 | §7.3 | 校準後 84–100M 平台（124.51–124.80），邊界僅超出內點最高 0.020% |
| **C5** | §7.3 數據表與全員對稱對照填入 2026-12-17 Java 實測；已知未解項明示 | 已修訂 | §3.2、§7.3、§8.3 | 集體怠惰（保底結構）、CJ/YG 被動差距、1,000 局正式掃描未跑，均未解 |

---

## 二十二、 v7.14 修訂摘要表（2026-12-17 被動平衡校準）

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 說明 |
| :---: | :--- | :---: | :--- | :--- |
| **B1** | 1,000 局正式平衡掃描執行（校準前基準） | 已實測 | §7.3、§8.3 | CJ 勝率 48.6%／名次 2.96、YG 27.5%／3.12、CUBE 0.4%／8.69、JYP 1.0%／7.66 |
| **B2** | 被動常數校準：HYBE promo +0.15→+0.13；YG volMult 1.4→1.15、revBonus +0.10→+0.06；Kakao／Blitzway revBonus +0.15→+0.14；CJ 正面加成 1.35×→1.20×、第二話題 25%／[+0.50,+1.10]→20%／[+0.20,+0.60]；CUBE costRate 0.75→0.35 並新增 revBonus +0.06；JYP 忠誠樓板 0.08→0.14；RBW 忠誠樓板 0.12→0.15；Fantagio 路人效用 +0.35→+0.42（SM、FNC 不變） | 已校準 | §3.2、§3.4(2) | 診斷：CJ 第二話題期望效用與 YG 波動 Jensen 效應為過強主因；CUBE／JYP 原被動量級不足。輿情常數集中至 `GameConfig` |
| **B3** | 校準後 1,000 局複測填入 | 已實測 | §3.2、§7.3、§8.3 | 名次差 5.73→0.88、股價差 79.9→5.4、勝率 5.9%～11.9%（JYP 略低於 6% 下限） |
| **B4** | 閉式同質化掃描成本修正（製作費率一律 1.0） | 已修訂 | §7.3 | CUBE 成本減免原滲入同質化掃描；修正後支配性四項驗收仍全過（argmax 100M→126.5，平台容差） |
| **B5** | 已知未解項更新 | 已修訂 | §7.3、§8.3 | 集體怠惰（保底結構）仍未解；被動差距已收斂至上列實測範圍 |

---

## 二十三、 v7.15 修訂摘要表（2026-12-17 保底全場平均掛鉤）

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 說明 |
| :---: | :--- | :---: | :--- | :--- |
| **D1** | 保底改全場平均掛鉤：base = 8 × clamp(全場平均名目投入/30, 0.25, 1.0)，休團同領 | 已實作 | §3.1、§7.3 | 消除全員對稱集體怠惰最優（零投入 106.0→85.8，基準 98.5 不變）；支配性掃描逐值不變。常數集中 `GameConfig`（`BASE_REV_FIELD_THRESHOLD`／`BASE_REV_FLOOR_RATIO`／`baseRevFor`），引擎、閉式掃描、平衡掃描共用同一公式 |
| **D2** | 三組效能基準實測填入 | 已實測 | §7.2、§8.3 | 100k 單 54.52／多 23.04ms、1M 單 538.16／多 407.81ms、5M 單 2,697.73／多 2,027.92ms（暖機 5、量測 15 中位數；本機 4 邏輯執行緒 CPU 受限） |
| **D3** | 已知未解項更新 | 已修訂 | §3.1、§7.3、§8.3 | 集體怠惰已處理；殘留：中等投入囚徒困境（結構性揭露）、被動平衡殘差、GUI 未桌面視覺驗證 |

---

## 二十四、 v7.16 修訂摘要表（2026-12-25 JavaFX GUI 與缺陷修正）

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 說明 |
| :---: | :--- | :---: | :--- | :--- |
| **F1** | GUI 由 Swing 全面改 JavaFX 21：`WarRoomApp`（Application + StackPane 雙畫面 + `warroom.css` 深色主題）、`PriceChartView`（Canvas 取代 `ChartPanel` Graphics2D）、TableView 排行榜、公司卡片改 Button 可鍵盤操作、狀態列 FlowPane 換行不截斷、中文字型執行期偵測（微軟正黑體 → Noto Sans CJK TC → PingFang TC） | 已實作 | §1、§2、§6、§8.2 | server／common／`NetworkClient` 維持零依賴；`NetworkClient` 改 UI 派送器注入（GUI 傳 `Platform::runLater`）。新增 `pom.xml`、`run-client.sh`、`scripts/javafx-env.sh`；`build.sh` 需 JavaFX 21，`test.sh` 無 JavaFX 時明示略過 GUI 編譯但測試完整執行。啟動參數 `--host/--port/--name/--join` |
| **F2** | 大廳席次可見缺陷：連線即建未加入 session 並先送 `PKT_LOBBY_STATE`；JOIN 失敗保留連線可換席重試；遊戲封包僅廣播已加入者；總 session 上限 64 | 已修正 | §2.1、§5.2、§6 | 舊版交握等待 JOIN，「連線查看席次」永遠收不到狀態，點到被佔席次還被斷線 |
| **F3** | `PKT_ROUND_START` 新增 `activeMode`（payload 8B → 12B） | 已修訂 | §5.2 | 非房主／中途加入者模式標籤於回合開始即同步，不必等 MARKET_TICK |
| **F4** | `LOBBY_WAIT`／`GAME_OVER` 決策直接拒絕（`ERR_INVALID_PARAM`）；GUI 賽季結束鎖定決策台 | 已修正 | §2.3、§5.2、§6 | 舊版排入 buffer 被 reset 清空，ACK 誤導「下一回合生效」 |
| **F5** | Client 送出失敗不再假設成功：`NetworkClient` 送出方法回傳是否實際寫出（含世代重檢防寫入舊 socket）；加入／決策／聊天／模式切換皆依結果更新 UI，聊天失敗保留輸入、過長不靜默截斷 | 已修正 | §6 | 舊版 void 送出在斷線競態下會讓 UI 卡在 joining、ACK 對照錯位、聊天文字遺失 |
| **F6** | 決策 ACK 對照重同步：同一時間一筆在途、dirty 合併、2 秒逾時清除重送 | 已修正 | §6 | 舊版 ACK 被拒（限頻／參數錯誤）後 FIFO 永久錯位，裁剪提示對照錯誤 |
| **F7** | 連線位址變更重連：已連線時改 IP／Port 再點卡片，先斷舊連線清席次狀態再連新位址 | 已修正 | §6 | 舊版默默加入舊伺服器 |
| **F8** | 視覺缺陷：表頭深色底、排行榜欄寬填滿不截現金欄、最小視窗（1100×700）版面不截斷、跑馬燈僅戰情室運轉、暱稱／聊天截斷不切 surrogate pair | 已修正 | §6 | Xvfb 截圖驗證大廳與戰情室（1440×900、1100×700）；Windows 實機視覺仍待確認 |
| **F9** | 測試 83 → 98：大廳席次先行、版本／佔位重試同連線、未加入不收遊戲封包、ROUND_START activeMode、賽季結束／大廳決策拒絕、NetworkClient 派送與送出回傳 | 已實測 | §7.3 | 本機 JDK 17 + JavaFX 21.0.6 全套 98/98；無 JavaFX 環境同樣 98/98（GUI 編譯略過明示） |

---

## 二十五、 v7.17 修訂摘要表（2026-12-25 改進清單三階段）

| 編號 | 修訂項目 | 修訂狀態 | 對應章節 | 說明 |
| :---: | :--- | :---: | :---: | :--- |
| **G1** | 腳本執行位元 CI 檢查、最小視窗 1100×700 → 1040×640、待實測第 1／3 項補填、README 已知限制更新與截圖收錄 | 已實作 | §6、§8.3 | CI 檢查 clone 後腳本 +x（遠端快照推送不帶執行位元，靠 CI 驗證真相）；經濟指標 30 局自對弈實測 |
| **G2** | 走勢圖 hover 浮動框＋排行榜聯動高亮、策略受眾 Tooltip、自家被動徽章與上回合收支摘要、新聞頭條庫 20 組 | 已實作 | §3.4、§6 | 頭條索引由既有 shock 衍生、零新增 RNG 抽取，golden 測試證明數值逐值不變 |
| **G3** | 結算對話框（頒獎卡片＋榜單＋CSV 戰報）、返回大廳（`PKT_LEAVE`）、快捷鍵 1–4／E／Enter、選配提示音（預設關） | 已實作 | §5.2、§6 | CSV 含最終榜單與每回合股價歷史 |
| **G4** | 特性化 AI 選配模式 `--ai=varied`（預設基準 AI 不變） | 已實作 | §3.1 | 依被動偏好出牌；校準與平衡掃描結論僅適用預設模式 |
| **G5** | 純觀戰模式（`companyId = -2`）與一鍵 Demo 腳本 `demo.sh`／`demo.ps1` | 已實作 | §5.2、§6、§8.2 | 觀戰不佔席次、決策台停用；Demo 啟動 server + 2–3 client 並清理子程序 |
| **G6** | 測試 98 → 116：頭條 golden／多樣性、觀戰收廣播與決策拒絕、房主返回移交、返回後重加入、觀戰轉加入、特性化 AI 偏好 | 已實測 | §7.3 | 本機 JDK 17 + JavaFX 21.0.6 全套通過 |
