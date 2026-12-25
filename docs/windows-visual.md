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
  2. `02-lobby-1100x700.png` 大廳最小視窗
  3. `03-war-1440x900.png` 戰情室（Round 6、走勢圖、排行榜、
     決策台、快訊跑馬燈、聊天）
  4. `04-war-1100x700.png` 戰情室最小視窗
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
  字型檢查）。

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
  邊框、125%/150% DPI 縮放行為不在驗證範圍；1100x700 是
  Scene 尺寸驗證最小版面，不等同縮放後的有效版面。
- harness 以 fabricated packets 驅動畫面，不驗證真 socket
  連線流程（該部分由 `TestMain` 的 Socket 整合測試覆蓋）；
  跑馬燈與倒數為即時動畫，截圖像素不要求逐次一致，資料內容
  為確定性公式。
- 本機 Linux dry-run（`--allow-missing-jhenghei` + Xvfb）僅證明
  流程可通；本機無正黑體時中文呈替代字型或豆腐字屬預期，
  不是 Windows 證據。
