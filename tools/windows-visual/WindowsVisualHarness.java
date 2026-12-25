import com.idolmarketmaker.client.WarRoomApp;
import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.Protocol;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.text.Font;
import javafx.stage.Stage;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Windows 視覺驗證 harness（tools/，不進主程式、不改生產程式碼）。
 *
 * <p>在同一 JVM 啟動 {@link WarRoomApp}，以 fabricated packets 直接驅動其
 * NetworkClient.Listener 回呼（不連 socket、無時序依賴、資料確定性公式產生），
 * 依序截大廳與戰情室於 1440x900、1100x700，並輸出字型證據報告。</p>
 *
 * <p>字型檢查預設嚴格：JavaFX Font families 必須含 "Microsoft JhengHei"，
 * 且 UI 實際解析字型須命中它，否則寫完報告後以 exit code 2 失敗，
 * 不以替代字型截圖充數。{@code --allow-missing-jhenghei} 僅供本機
 * （如 Linux Xvfb 無正黑體）dry-run 驗流程，報告會明示 dry-run 模式；
 * GitHub Windows workflow 不傳此參數。</p>
 *
 * <p>用法：{@code WindowsVisualHarness --out=<目錄> [--allow-missing-jhenghei]}</p>
 */
public final class WindowsVisualHarness {

    private static final String REQUIRED_FONT = "Microsoft JhengHei";
    /** 與 WarRoomApp.detectFontFamily 相同的優先序，報告用來對照實際命中。 */
    private static final String[] FONT_CANDIDATES = {
            "Microsoft JhengHei", "Noto Sans CJK TC", "PingFang TC"};

    private final Path outDir;
    private final boolean allowMissingFont;
    private final List<String> diag = new ArrayList<>();
    private final List<String> fontReport = new ArrayList<>();

    private WarRoomApp app;
    private Stage stage;

    private WindowsVisualHarness(Path outDir, boolean allowMissingFont) {
        this.outDir = outDir;
        this.allowMissingFont = allowMissingFont;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        Path out = Path.of("windows-visual-out");
        boolean allowMissing = false;
        for (String arg : args) {
            if (arg.startsWith("--out=")) {
                out = Path.of(arg.substring("--out=".length()));
            } else if (arg.equals("--allow-missing-jhenghei")) {
                allowMissing = true;
            } else {
                System.err.println("unknown argument: " + arg);
                System.err.println("usage: WindowsVisualHarness --out=<dir>"
                        + " [--allow-missing-jhenghei]");
                System.exit(1);
            }
        }
        Files.createDirectories(out);
        WindowsVisualHarness harness = new WindowsVisualHarness(out, allowMissing);
        int code;
        try {
            code = harness.run();
        } catch (Throwable t) {
            t.printStackTrace();
            harness.diag.add("harness.error=" + t);
            code = 1;
        }
        harness.writeReports();
        System.out.println("harness exit=" + code + " out=" + out.toAbsolutePath());
        System.exit(code);
    }

    private int run() throws Exception {
        diag.add("os.name=" + System.getProperty("os.name"));
        diag.add("os.version=" + System.getProperty("os.version"));
        diag.add("os.arch=" + System.getProperty("os.arch"));
        diag.add("java.version=" + System.getProperty("java.version"));
        diag.add("javafx.version=" + Font.class.getModule().getDescriptor()
                .version().map(Object::toString).orElse("unknown"));
        diag.add("mode=" + (allowMissingFont
                ? "dry-run-allow-missing-jhenghei" : "strict"));

        startApp();
        boolean fontOk = checkFonts();
        if (!fontOk && !allowMissingFont) {
            fontReport.add("result=FAIL: " + REQUIRED_FONT
                    + " not resolved by JavaFX/UI; refusing to screenshot"
                    + " with a substitute font");
            System.err.println("ERROR: " + REQUIRED_FONT
                    + " missing or not resolved; see font-report.txt");
            return 2;
        }
        if (!fontOk) {
            fontReport.add("result=DRY-RUN: font check bypassed by"
                    + " --allow-missing-jhenghei; screenshots are flow"
                    + " evidence only, not Windows font evidence");
        } else {
            fontReport.add("result=PASS: " + REQUIRED_FONT
                    + " present and resolved by UI labels");
        }

        // 大廳：fabricated 席次（房主 + 一名真人 + 一席 AI 接管）。
        fx(() -> app.onLobbyState(lobbyState()));
        settle();
        resizeScene(1440, 900);
        shot("01-lobby-1440x900.png");
        resizeScene(1100, 700);
        shot("02-lobby-1100x700.png");

        // 戰情室：加入為房主（Round 6 進行中）、決策 ACK、快訊與聊天。
        resizeScene(1440, 900);
        fx(() -> {
            app.onJoinResult(joinResult());
            app.onLobbyState(lobbyState());
            app.onDecisionAck(new Protocol.DecisionAck(6, false, 37.0f, 1.5f));
            app.onNewsEvent(new Protocol.NewsEvent(5,
                    "CJ-Mnet 新人團體回歸舞台話題衝上熱搜，海外粉絲討論量創新高"));
            app.onChat(new Protocol.Chat(5, "這回合我先衝音源，大家手下留情"));
            app.onChat(new Protocol.Chat(0, "戰情室視覺驗證中，字型與版面檢查"));
        });
        // 等「尚未連線，決策未送出」暫態提示（3 秒）消失再截，避免遮住版面判讀。
        Thread.sleep(3400);
        settle();
        shot("03-war-1440x900.png");
        resizeScene(1100, 700);
        shot("04-war-1100x700.png");
        return 0;
    }

    // ------------------------------------------------------------------
    // Fabricated packets（確定性公式，無隨機、無 socket）
    // ------------------------------------------------------------------

    private static Protocol.LobbyState lobbyState() {
        byte[] seats = new byte[GameConfig.NUM_COMPANIES];
        String[] names = new String[GameConfig.NUM_COMPANIES];
        java.util.Arrays.fill(names, "");
        seats[0] = 1;
        names[0] = "社長";
        seats[3] = 2; // AI 接管
        seats[5] = 1;
        names[5] = "阿哲";
        return new Protocol.LobbyState(0, seats, names);
    }

    private static Protocol.JoinResult joinResult() {
        int roundsDone = 6;
        double[] drift = {2.2, -1.8, -0.9, -3.4, 0.6, 1.4,
                -2.6, 3.0, -1.2, 2.8, 4.2};
        float[][] history = new float[roundsDone + 1][GameConfig.NUM_COMPANIES];
        for (int r = 0; r <= roundsDone; r++) {
            for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
                history[r][i] = (float) (GameConfig.INITIAL_PRICE
                        + drift[i] * r + 4.0 * Math.sin(r * 0.9 + i * 1.3));
            }
        }
        float[] cash = new float[GameConfig.NUM_COMPANIES];
        for (int i = 0; i < cash.length; i++) {
            cash[i] = 58.0f + ((i * 13) % 47);
        }
        cash[0] = 88.5f;
        return new Protocol.JoinResult(true, 0, true, roundsDone, 9000, 1,
                GameConfig.DEFAULT_NUM_FANS, cash, history);
    }

    // ------------------------------------------------------------------
    // 字型證據
    // ------------------------------------------------------------------

    private boolean checkFonts() throws Exception {
        AtomicReference<List<String>> familiesRef = new AtomicReference<>();
        AtomicReference<Set<String>> uiFontsRef = new AtomicReference<>();
        fx(() -> {
            familiesRef.set(Font.getFamilies());
            uiFontsRef.set(sampleUiLabelFonts(stage.getScene().getRoot()));
        });
        List<String> families = familiesRef.get();
        boolean present = families.contains(REQUIRED_FONT);
        List<String> related = families.stream()
                .filter(f -> f.contains("JhengHei") || f.contains("Noto Sans CJK")
                        || f.contains("PingFang"))
                .toList();
        String detected = null;
        for (String candidate : FONT_CANDIDATES) {
            if (families.contains(candidate)) {
                detected = candidate;
                break;
            }
        }
        Set<String> uiFonts = uiFontsRef.get();
        boolean uiHit = uiFonts.contains(REQUIRED_FONT);

        fontReport.add("requiredFont=" + REQUIRED_FONT);
        fontReport.add("fontFamilies.total=" + families.size());
        fontReport.add("fontFamilies.related=" + String.join(",", related));
        fontReport.add("fontFamilies.containsRequired=" + present);
        fontReport.add("warRoomDetectCandidate=" + detected);
        fontReport.add("uiLabelFontFamilies=" + String.join(",", uiFonts));
        fontReport.add("uiLabelResolvesRequired=" + uiHit);
        return present && REQUIRED_FONT.equals(detected) && uiHit;
    }

    /** 蒐集含 CJK 文字之 Label 的實際解析字型家族（CSS 套用後）。 */
    private static Set<String> sampleUiLabelFonts(Parent root) {
        root.applyCss();
        root.layout();
        Set<String> fonts = new LinkedHashSet<>();
        collectLabelFonts(root, fonts);
        return fonts;
    }

    private static void collectLabelFonts(Node node, Set<String> fonts) {
        if (node instanceof Label label && label.getText() != null
                && label.getText().chars().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF)) {
            fonts.add(label.getFont().getFamily());
        }
        if (node instanceof Parent parent) {
            for (Node child : parent.getChildrenUnmodifiable()) {
                collectLabelFonts(child, fonts);
            }
        }
    }

    // ------------------------------------------------------------------
    // JavaFX 啟動 / 同步 / 截圖
    // ------------------------------------------------------------------

    private void startApp() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Platform.setImplicitExit(false);
        Platform.startup(() -> {
            try {
                app = new WarRoomApp();
                stage = new Stage();
                app.start(stage);
            } catch (Throwable t) {
                error.set(t);
            } finally {
                started.countDown();
            }
        });
        if (!started.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("JavaFX startup timed out");
        }
        if (error.get() != null) {
            throw new IllegalStateException("WarRoomApp.start failed", error.get());
        }
        settle();
    }

    private interface FxAction {
        void run() throws Exception;
    }

    private void fx(FxAction action) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                error.set(t);
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("FX action timed out");
        }
        if (error.get() != null) {
            throw new IllegalStateException("FX action failed", error.get());
        }
    }

    /** 等 CSS/layout 與動畫脈衝穩定（固定等待，資料本身確定性）。 */
    private void settle() throws Exception {
        fx(() -> {
            Parent root = stage.getScene().getRoot();
            root.applyCss();
            root.layout();
        });
        Thread.sleep(450);
        fx(() -> {
            Parent root = stage.getScene().getRoot();
            root.applyCss();
            root.layout();
        });
    }

    /** 調整視窗使 Scene 盡量精確為目標尺寸（扣除視窗邊框差）。 */
    private void resizeScene(int width, int height) throws Exception {
        fx(() -> {
            stage.setWidth(width);
            stage.setHeight(height);
        });
        settle();
        fx(() -> {
            Scene scene = stage.getScene();
            stage.setWidth(stage.getWidth() + (width - scene.getWidth()));
            stage.setHeight(stage.getHeight() + (height - scene.getHeight()));
        });
        settle();
    }

    private void shot(String fileName) throws Exception {
        AtomicReference<WritableImage> imageRef = new AtomicReference<>();
        fx(() -> {
            Parent root = stage.getScene().getRoot();
            root.applyCss();
            root.layout();
            imageRef.set(stage.getScene().snapshot(null));
        });
        WritableImage image = imageRef.get();
        int w = (int) Math.round(image.getWidth());
        int h = (int) Math.round(image.getHeight());
        BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        PixelReader reader = image.getPixelReader();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                bi.setRGB(x, y, reader.getArgb(x, y));
            }
        }
        File file = outDir.resolve(fileName).toFile();
        if (!ImageIO.write(bi, "png", file)) {
            throw new IllegalStateException("ImageIO png writer missing");
        }
        diag.add("shot." + fileName + "=" + w + "x" + h
                + " bytes=" + Files.size(file.toPath()));
        System.out.println("shot " + fileName + " " + w + "x" + h);
    }

    private void writeReports() {
        try {
            Files.write(outDir.resolve("font-report.txt"), fontReport,
                    StandardCharsets.UTF_8);
            Files.write(outDir.resolve("diagnostics.txt"), diag,
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.err.println("failed to write reports: " + e);
        }
    }
}
