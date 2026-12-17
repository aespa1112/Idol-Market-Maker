# 造星操盤手：Idol Market Maker

多人連線娛樂資本模擬戰情室 — Java 視窗與網路程式設計期末專題。

> **學術教學免責聲明**：本專題為大學資訊工程學系「視窗與網路程式設計」課程教學與系統架構展示用途。遊戲內所有企業代號、特性數值、股價波動與突發新聞事件均為純屬虛構之數學模擬設定，與現實世界任何娛樂公司之實際營運狀況無關。

完整規格見 [`docs/SPEC-v7.15.md`](docs/SPEC-v7.15.md)（v7.15 保底全場平均掛鉤版，2026-12-17）。

## 架構摘要

純 Java（JDK 17+）、零第三方依賴。權威伺服器架構，最多 11 名玩家同場操盤，
未滿員席次由規則式 AI 補齊，每局 12 回合、每回合決策窗口 12 秒。

| 模組 | 內容 |
|---|---|
| `com.idolmarketmaker.common` | `Protocol`（Length-Prefixed 二進位協定、14 種封包、錯誤碼、防禦檢核）、`GameConfig`（全域參數、11 社特性、策略表、成本裁剪） |
| `com.idolmarketmaker.server` | `MarketServer`（TCP 8888、有界寫出佇列、心跳、主控台指令）、`MarketState`（四階段狀態機、原子搶位、帳務結算）、`SimulationEngine`（100 萬粉絲、固定 16 切片、確定性三流 RNG、單／多執行緒位元一致）、`BenchmarkRunner`（離線效能與平衡掃描） |
| `com.idolmarketmaker.client` | `WarRoomApp`（Swing 雙畫面戰情室）、`NetworkClient`（背景收發、心跳不經 EDT）、`ChartPanel`（Graphics2D 焦點凸顯走勢圖） |

核心設計：

- **協定**：`[payloadLen:int][packetId:short][payload]`，`payloadLen ≤ 8192`，
  字串 modified UTF-8 並有欄位上限；每連線獨立 64 幀有界寫出佇列，慢客戶端斷線由 AI 接管。
- **狀態機**：`LOBBY_WAIT → DECIDING → LOCKED → SIMULATING → BROADCAST → (GAME_OVER)`，
  單發排程自我鏈接；鎖定期決策排入 `nextRoundBuffer`（Last-Write-Wins）；
  結算失敗／逾時跳過該回合不重試，Round 12 失敗直接進 `GAME_OVER`。
- **模擬**：異質代理人 Logit 效用＋消費外部選項＋共同衝擊＋輿情事件；
  三條獨立 RNG 流（事件 1001、共同衝擊 1002、切片 0–15），固定切片種子與
  循序歸約保證同一 JVM 內單／多執行緒輸出 `Arrays.equals` 位元一致。
- **經濟**：貨幣單位百萬美元；初始現金 100M、股價 100；成本地板、主動休團、
  強制財務重整與資金防呆裁剪（`quality_clamped` → `quality_effective`）。
- **v7.13 校準常數（2026-12-17）**：宣傳權重 `GROUP_WB = [0.776, 1.455, 1.164]`
  （v7.12 值 ×0.97）、忠誠 gain `1.25`／上限 `+0.08`、股價 cashScore 係數 `0.04`。
  支配性掃描實測 argmax 為 84–100M 平台，依平台容差定義四項驗收全過
  （v7.14 複測 100M → 126.5，內點最高 92M → 126.44）。
- **v7.14 被動平衡校準（2026-12-17）**：1,000 局平衡掃描（100,000 粉絲）校準前
  CJ-Mnet 勝率 48.6%、YG 27.5%，CUBE／JYP 墊底；下修 CJ 第二話題與 YG 波動、
  補強 CUBE／JYP／RBW／Fantagio 後，平均名次差 5.73 → 0.88、勝率 5.9%～11.9%。

## 編譯與執行（JDK 17+）

### Linux / macOS

```bash
./build.sh
java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer --port=8888 --cores=8
java -cp out com.idolmarketmaker.client.WarRoomApp
java -Xmx2G -cp out com.idolmarketmaker.server.BenchmarkRunner --cores=8 --fans=1000000
./test.sh
```

手動編譯等效指令：

```bash
mkdir -p out
javac -encoding UTF-8 -d out $(find src -name "*.java")
```

### Windows（CMD）

```cmd
if not exist out mkdir out
dir /s /b src\*.java > sources.txt
javac -encoding UTF-8 -d out @sources.txt
java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer --port=8888 --cores=8
java -cp out com.idolmarketmaker.client.WarRoomApp
java -Xmx2G -cp out com.idolmarketmaker.server.BenchmarkRunner --cores=8 --fans=1000000
```

### Windows（PowerShell）

```powershell
New-Item -ItemType Directory -Force -Name out | Out-Null
Get-ChildItem -Recurse -Filter *.java src | Select-Object -ExpandProperty FullName | Set-Content -Encoding ASCII sources.txt
javac -encoding UTF-8 -d out "@sources.txt"
java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer --port=8888 --cores=8
java -cp out com.idolmarketmaker.client.WarRoomApp
java -Xmx2G -cp out com.idolmarketmaker.server.BenchmarkRunner --cores=8 --fans=1000000
```

伺服器主控台指令：`shutdown`（優雅關閉）、`reset`（立即重開新賽季，連線保留、席次清空）。

## 測試

```bash
./test.sh
```

涵蓋協定幀編解碼與防禦檢核、狀態機轉移與決策優先序、成本裁剪／休團／重整、
模擬確定性（同種子單／多執行緒位元一致）、結算失敗復原、房主移交與
Socket 整合（加入、決策、聊天、心跳、模式切換權限）。

- **v7.15 保底全場平均掛鉤（2026-12-17）**：保底改為
  `8 × clamp(全場平均名目投入/30, 0.25, 1.0)`，休團同領；全員對稱零投入
  106.0 → 85.8（基準 98.5 不變），集體怠惰不再最優，支配性掃描逐值不變。
  三組效能基準實測填入規格 §7.2（1M 單執行緒中位數 538.16ms < 1 秒目標）。

## 已知限制（v7.15，2026-12-17）

- **中等投入囚徒困境（結構性揭露）**：全員中等投入對稱股價仍高於全員基準，
  屬集體最適低於個人最適；排名制下個人誘因方向正確，不另行處理。
- **被動平衡殘差**：v7.14 校準後 1,000 局掃描平均名次 5.74～6.62、勝率
  5.9%～11.9%；JYP-Star 勝率 5.9% 略低於輔助目標下限 6%，CJ-Mnet 平均名次
  6.62 為最末，其餘 10 社勝率皆在 9% ± 3% 區間內。
