# Windows runner 視覺驗證

本機 Linux 無 Windows、無 Microsoft JhengHei（微軟正黑體），JavaFX
大廳／戰情室在真 Windows 上的渲染與字型命中無法目視確認。本批比照
JAVA-FINAL Batch BD，以 GitHub Actions `windows-latest` runner
（真 Windows）補驗，不需在本機安裝 Windows。

## 組成

- `tools/windows-visual/WindowsVisualHarness.java`：截圖 harness，
  放 `tools/` 不進主程式、不改生產程式碼。同一 JVM 啟動
  `WarRoomApp`，以 fabricated packets 直接驅動其
  `NetworkClient.Listener` 回呼（不連 socket、無時序依賴、資料以
  確定性公式產生），Scene snapshot 依序截圖：
  1. `01-lobby-1440x900.png` 大廳（席次狀態：房主／真人／AI 接管）
  2. `02-lobby-1040x640.png` 大廳最小視窗
  3. `03-war-1440x900.png` 戰情室（Round 6、走勢圖、排行榜、
     決策台、快訊跑馬燈、聊天）
  4. `04-war-1040x640.png` 戰情室最小視窗
  5. `05-live-socket-war-1440x900.png` 真 socket 戰情室
     （`--mode=live-socket`：同 JVM 起 `MarketServer` ephemeral
     port，`WarRoomApp` 以 `--host/--port/--name/--join=0` 真連線
     加入；確定性輪詢 UI 狀態等 Round 1＋決策 ACK，逾時附 Label
     診斷失敗）
  6. `06-war-scale125.png`／`07-war-scale150.png` DPI 縮放模擬
  8. `08-war-hover-highlight.png` 走勢圖 hover 浮動框＋排行榜聯動高亮
     （`--mode=scale`，workflow 分開 JVM 以
     `-Dglass.win.uiScale=1.25`／`1.5` 啟動；harness 先驗
     Stage/Screen outputScale 與期望相符，未生效 exit 3 不截圖，
     不拿 100% 圖充數；生效後以有效工作區邏輯尺寸
     1440/scale × 900/scale 截圖，受視窗最小尺寸約束時報告
     記錄實際 Scene 尺寸）
- 字型證據 `font-report.txt`：JavaFX `Font.getFamilies()` 是否含
  `Microsoft JhengHei`、相關家族清單、`WarRoomApp` 字型偵測優先序
  的命中候選、含 CJK 文字 Label 的實際解析字型家族。預設嚴格：
  任一不命中，harness 寫完報告後以 exit code 2 失敗、不截圖，
  不以替代字型充數。`--allow-missing-jhenghei` 僅供本機 dry-run
  驗流程（報告明示 dry-run 模式），workflow 不傳此參數。
- `.github/workflows/windows-visual.yml`：`windows-latest`、
  Temurin 17；JavaFX 21.0.6 由 `pom.xml` 既有依賴經 Maven 取得
  （Windows classifier 自動解析，版本與產品一致，不另外下載 SDK）；
  先印 Windows 版本與 JhengHei 存在性，缺字型時嘗試
  `Add-WindowsCapability Language.Fonts.Hant`，仍缺則明確失敗；
  以軟體渲染（`-Dprism.order=sw`）跑 harness；截圖與報告上傳
  artifact `windows-visual`（`if: always()`）；最後驗證預期產物
  齊全，缺任一使 job 失敗。
- 診斷檔：`diagnostics.txt`（OS／Java／JavaFX 版本／模式／每張
  截圖尺寸與大小）、`runner-diagnostics.txt`（runner OS 與系統
  字型檢查）、`live-socket-report.txt`（真連線 port／加入／ACK
  證據）、`scale125-report.txt`／`scale150-report.txt`
  （outputScale 證據與實際邏輯 Scene 尺寸）。
- 一般 CI `.github/workflows/ci.yml`：push 與 pull_request 都跑
  （不過濾路徑），ubuntu-latest、Temurin 17，Maven 編譯主程式
  （含 JavaFX GUI）與測試後執行 `TestMain` 全套。

## 觸發與判讀

- 相關路徑（harness、workflow、client 套件、resources、pom.xml）
  的 PR 自動觸發——這是合併前實跑路徑。`workflow_dispatch` 需本檔
  已在預設分支（main）才生效，供合併後手動重跑。
- 到 Actions 執行頁下載 artifact `windows-visual`，逐張目視：
  中文無豆腐字、版面無截斷重疊、`font-report.txt` 結果為 PASS 且
  UI Label 實際字型為 Microsoft JhengHei。

## 已知限制

- runner 映像（Windows Server 系）與使用者 Windows 11 zh_TW
  桌面不完全相同：字型集、顯示縮放、DirectWrite 細節可能有差；
  JhengHei 若靠 capability 安裝補上，證明的是「有字型時命中」，
  不等同 zh_TW 桌面預設環境。桌面實機確認仍是最終證據。
- 截圖為 Scene snapshot（軟體渲染），非桌面合成器截圖：視窗
  邊框不在驗證範圍；1040x640 是 Scene 尺寸驗證最小版面。
- 125%/150% 圖以 `glass.win.uiScale` 強制 JavaFX UI 縮放模擬，
  並驗 outputScale 證據；不等同 Windows 桌面真 DPI 設定下的
  視窗邊框、任務列與多螢幕行為，Win11 zh_TW 實機仍未驗。
  150% 有效工作區邏輯尺寸（960x600）低於視窗最小尺寸
  （1040x640），實際 Scene 會被最小尺寸撐大，報告如實記錄。
- 01–04、06–08 以 fabricated packets 驅動畫面（確定性）；
  05 為真 socket 加入流程。跑馬燈與倒數為即時動畫，截圖像素
  不要求逐次一致。
- 本機 Linux dry-run（`--allow-missing-jhenghei` + Xvfb）僅證明
  流程可通；本機無正黑體時中文呈替代字型或豆腐字屬預期，
  不是 Windows 證據。
