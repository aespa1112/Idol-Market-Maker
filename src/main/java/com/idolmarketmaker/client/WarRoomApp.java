package com.idolmarketmaker.client;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.Protocol;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import javafx.animation.AnimationTimer;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.RadioButton;
import javafx.scene.control.Slider;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Font;
import javafx.scene.text.Text;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;

/**
 * 《造星操盤手 Idol Market Maker》JavaFX 戰情室（規格 §6，v7.16 起取代 Swing 版）。
 *
 * <p>StackPane 雙畫面：連線大廳（3×4 公司卡片，可鍵盤操作）與戰情室
 * （BorderPane 五區：北回合／倒數／模式／跑馬燈、中走勢圖、東排行榜、
 * 南決策台、西聊天室）。深色金融終端配色，背景 {@code #181A20}，
 * 樣式見 {@code warroom.css}。</p>
 *
 * <p>執行緒：{@link NetworkClient} 經 {@code Platform::runLater} 派送，
 * 本類別所有 listener 回呼與 UI 更新皆在 FX Application Thread；
 * 連線（阻塞）另開背景執行緒。決策送出採 200ms debounce + 本地限頻
 * （每秒 &le; 10 次），且同一時間只允許一筆未確認決策在途：
 * ACK 遺失／被拒時以 2 秒逾時重同步，避免 ACK 對照 FIFO 永久錯位。
 * 每回合 ROUND_START 自動送出目前決策，確保未操作滑桿時也有決策登記。</p>
 *
 * <p>啟動參數（皆可選）：{@code --host=IP --port=N --name=暱稱 --join=公司ID|-1}；
 * 給了 host 先連線查看席次，給了 join 直接連線加入該席（-1 隨機）。</p>
 */
public final class WarRoomApp extends Application implements NetworkClient.Listener {

    private static final String GOOD = "#66BB6A";
    private static final String BAD = "#EF5350";
    private static final String WARN = "#FFCA28";
    private static final String ACCENT = "#4FC3F7";
    private static final String MUTED = "#9AA0AE";

    /** 11 社定位風格（規格 §3.2），索引即 companyId。 */
    private static final String[] COMPANY_STYLES = {
        "資本擴張型", "製作工藝型", "大眾口碑型", "精品爆發型", "串流生態型",
        "媒體霸權型", "自給創作型", "樂團巡演型", "影視商務型", "聲樂口碑型",
        "雙棲門面型"
    };

    private static final int DEBOUNCE_MS = 200;
    private static final int MAX_DECISIONS_PER_SECOND = 10;
    private static final long MIN_CHAT_INTERVAL_MS = 550; // 伺服器限頻 2 則/秒
    private static final int MAX_CHAT_BYTES = 512;        // modified UTF-8 上限（規格 §5.2）
    private static final int ACK_TIMEOUT_MS = 2000;

    /** 已送出且等待 ACK 的決策，供裁剪對照（同一時間至多一筆在途）。 */
    private record SentDecision(float budget, float quality, boolean eco) {
    }

    /** 排行榜列資料（rank 依股價排序後固定，表格不開放使用者重排）。 */
    private record LeaderRow(int rank, int companyId, String company, String operator,
                             String price, String change, double changePct, String cash) {
    }

    private final NetworkClient client = new NetworkClient(this, Platform::runLater);

    private Stage stage;
    private StackPane root;
    private Node lobbyPane;
    private Node warPane;
    private String fontFamily;
    private int alertShowing;

    // ---- 大廳元件 ----
    private final TextField hostField = new TextField("127.0.0.1");
    private final TextField portField =
            new TextField(String.valueOf(GameConfig.DEFAULT_PORT));
    private final TextField nameField = new TextField("社長");
    private final Button connectButton = new Button("連線");
    private final Button spectateButton = new Button("觀戰");
    private final Label statusLight = new Label("●");
    private final Label statusLabel = new Label("未連線：輸入伺服器位址後，點選公司卡片加入");
    private final Button[] companyCards = new Button[GameConfig.NUM_COMPANIES];
    private final Label[] cardSeatLabels = new Label[GameConfig.NUM_COMPANIES];
    private Button randomCard;

    // ---- 戰情室元件 ----
    private final Label roundLabel = new Label("Round – / " + GameConfig.TOTAL_ROUNDS);
    private final ProgressBar countdownBar = new ProgressBar(0);
    private final Label countdownLabel = new Label("");
    private final Button modeButton = new Button();
    private final Label modeLabel = new Label();
    private final Label computeLabel = new Label("結算耗時：—");
    private final Label fanLabel = new Label("粉絲規模：—");
    private final MarqueePane marquee = new MarqueePane();
    private final Label ownCompanyLabel = new Label("");
    private final Label ownInfoLabel = new Label("");
    private final CheckBox top5Check = new CheckBox("僅顯示前 5 強");
    private final PriceChartView chart = new PriceChartView();
    private final TableView<LeaderRow> table = new TableView<>();
    private final TextArea chatArea = new TextArea();
    private final TextField chatField = new TextField();
    private final Slider budgetSlider = new Slider(0, 1000, 370);
    private final Label budgetValueLabel = new Label("");
    private final Slider qualitySlider = new Slider(5, 30, 15);
    private final Label qualityValueLabel = new Label("");
    private final RadioButton[] strategyButtons =
            new RadioButton[GameConfig.STRATEGY_NAMES.length];
    private final CheckBox ecoCheck = new CheckBox(
            String.format("主動休團（維持費 %.0fM）", GameConfig.ECO_OPEX));
    private final Label costLabel = new Label("");
    private final Label ackLabel = new Label("");
    private final Label transientLabel = new Label("");
    private final Button submitButton = new Button("提交決策");
    private final Button returnLobbyButton = new Button("返回大廳");
    private final CheckBox soundCheck = new CheckBox("提示音");

    // ---- 計時器（皆在 FX 執行緒觸發）----
    private final Timeline countdownTimer = new Timeline(
            new KeyFrame(Duration.millis(100), e -> tickCountdown()));
    private final PauseTransition debounceTimer =
            new PauseTransition(Duration.millis(DEBOUNCE_MS));
    private final PauseTransition retryTimer = new PauseTransition(Duration.millis(120));
    private final PauseTransition transientTimer = new PauseTransition(Duration.seconds(3));
    private final PauseTransition ackTimeoutTimer =
            new PauseTransition(Duration.millis(ACK_TIMEOUT_MS));

    // ---- 遊戲狀態 ----
    private int assignedId = -1;
    private int hostId = -1;
    private boolean isHost;
    private boolean inWarRoom;
    private boolean connecting;
    private boolean joining;
    private boolean gameOver;
    private String myName = "";
    private String connectedHost;
    private int connectedPort = -1;
    private int currentRound;
    private int activeMode;
    private int pendingMode;
    private boolean modeSwitchPending;
    private final List<float[]> priceHistory = new ArrayList<>();
    private final float[] cash = new float[GameConfig.NUM_COMPANIES];
    private final float[] prices = new float[GameConfig.NUM_COMPANIES];
    private final float[] revenues = new float[GameConfig.NUM_COMPANIES];
    private final byte[] seatType = new byte[GameConfig.NUM_COMPANIES];
    private final String[] playerNames = new String[GameConfig.NUM_COMPANIES];

    private long countdownEndAt;
    private long countdownWindowMs;
    private boolean suppressDecisionEvents;
    private SentDecision pendingAck;
    private boolean decisionDirty;
    private final ArrayDeque<Long> decisionSendTimes = new ArrayDeque<>();
    private long lastChatSentAt;
    private String lastSummary;
    private int lastBeepSecond = -1;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage primaryStage) {
        this.stage = primaryStage;
        Arrays.fill(cash, (float) GameConfig.INITIAL_CASH);
        Arrays.fill(prices, (float) GameConfig.INITIAL_PRICE);
        Arrays.fill(playerNames, "");
        fontFamily = detectFontFamily();
        chart.setFontFamily(fontFamily);

        countdownTimer.setCycleCount(Timeline.INDEFINITE);
        debounceTimer.setOnFinished(e -> submitDecision());
        retryTimer.setOnFinished(e -> submitDecision());
        transientTimer.setOnFinished(e -> transientLabel.setText(""));
        ackTimeoutTimer.setOnFinished(e -> onAckTimeout());

        lobbyPane = buildLobby();
        warPane = buildWarRoom();
        warPane.setVisible(false);
        root = new StackPane(lobbyPane, warPane);
        if (fontFamily != null) {
            root.setStyle("-fx-font-family: '" + fontFamily + "';");
        }

        Scene scene = new Scene(root, 1440, 900);
        scene.addEventFilter(KeyEvent.KEY_PRESSED, this::onShortcutKey);
        scene.getStylesheets().add(
                getClass().getResource("/warroom.css").toExternalForm());
        primaryStage.setTitle("造星操盤手 Idol Market Maker — 戰情室");
        primaryStage.setScene(scene);
        primaryStage.setMinWidth(1040);
        primaryStage.setMinHeight(640);
        primaryStage.show();

        refreshLobbyCards();
        refreshDecisionLabels();
        refreshCostLabel();
        applyLaunchArgs();
    }

    @Override
    public void stop() {
        marquee.stopScrolling();
        client.close();
    }

    /**
     * 中文字型偵測：JavaFX CSS font-family 只取第一個家族、缺字不 fallback，
     * 故執行期偵測第一個存在的家族（Windows 微軟正黑體優先）。
     */
    private static String detectFontFamily() {
        List<String> families = Font.getFamilies();
        for (String candidate : new String[]{
                "Microsoft JhengHei", "Noto Sans CJK TC", "PingFang TC"}) {
            if (families.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 啟動參數：--host/--port/--name 預填，--join 直接加入、只給 host 則連線看席次。 */
    private void applyLaunchArgs() {
        if (getParameters() == null) {
            return; // 非 launch() 啟動（如嵌入式 harness）時無啟動參數
        }
        Map<String, String> named = getParameters().getNamed();
        if (named.containsKey("host")) {
            hostField.setText(named.get("host"));
        }
        if (named.containsKey("port")) {
            portField.setText(named.get("port"));
        }
        if (named.containsKey("name")) {
            nameField.setText(named.get("name"));
        }
        String join = named.get("join");
        if (join != null) {
            try {
                connectThen(Integer.parseInt(join.trim()));
            } catch (NumberFormatException e) {
                setStatus("啟動參數 --join 須為公司 ID 或 -1：" + join, BAD);
            }
        } else if (named.containsKey("host")) {
            connectThen(null);
        }
    }

    // =====================================================================
    // 大廳
    // =====================================================================

    private Node buildLobby() {
        BorderPane lobby = new BorderPane();
        lobby.setPadding(new Insets(14, 16, 14, 16));
        BorderPane.setMargin(lobby, Insets.EMPTY);

        Label title = new Label("造星操盤手  Idol Market Maker");
        title.getStyleClass().add("title-label");
        Label subtitle = new Label("11 大娛樂勢力 · 12 回合資本戰 · 選擇一家公司開始操盤");
        subtitle.getStyleClass().add("muted-label");

        hostField.setPrefColumnCount(12);
        portField.setPrefColumnCount(6);
        nameField.setPrefColumnCount(12);
        connectButton.setTooltip(new Tooltip("僅連線查看席次狀態，不加入遊戲"));
        connectButton.setOnAction(e -> connectThen(null));
        spectateButton.setTooltip(new Tooltip("純觀戰：不佔席次，即時看走勢／排行榜／新聞"));
        spectateButton.setOnAction(e -> onCardClicked(Protocol.SPECTATOR_ID));

        FlowPane inputs = new FlowPane(8, 6,
                fieldLabel("伺服器 IP"), hostField,
                fieldLabel("Port"), portField,
                fieldLabel("社長暱稱"), nameField,
                connectButton, spectateButton);
        inputs.setAlignment(Pos.CENTER_LEFT);

        VBox north = new VBox(8, title, subtitle, inputs);
        lobby.setTop(north);
        BorderPane.setMargin(north, new Insets(0, 0, 10, 0));

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        for (int col = 0; col < 4; col++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setPercentWidth(25);
            grid.getColumnConstraints().add(cc);
        }
        for (int row = 0; row < 3; row++) {
            RowConstraints rc = new RowConstraints();
            rc.setPercentHeight(100.0 / 3);
            grid.getRowConstraints().add(rc);
        }
        for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
            Button card = buildCompanyCard(i);
            grid.add(card, i % 4, i / 4);
        }
        randomCard = buildRandomCard();
        grid.add(randomCard, 3, 2);
        lobby.setCenter(grid);

        statusLight.setStyle("-fx-text-fill: " + BAD + "; -fx-font-size: 16px;"
                + " -fx-font-weight: bold;");
        statusLabel.getStyleClass().add("muted-label");
        statusLabel.setWrapText(true);
        HBox south = new HBox(8, statusLight, statusLabel);
        south.setAlignment(Pos.CENTER_LEFT);
        lobby.setBottom(south);
        BorderPane.setMargin(south, new Insets(10, 0, 0, 0));
        return lobby;
    }

    private Button buildCompanyCard(int companyId) {
        Label name = new Label(GameConfig.COMPANY_NAMES[companyId]);
        name.getStyleClass().add("card-name");
        name.setStyle("-fx-text-fill: " + PriceChartView.colorCss(companyId) + ";");
        name.setWrapText(true);
        Label style = new Label(COMPANY_STYLES[companyId]);
        style.getStyleClass().add("card-style");
        Label passive = new Label(passiveText(companyId));
        passive.getStyleClass().add("card-passive");
        passive.setWrapText(true);
        Label seat = new Label("○ 空位可選");
        seat.getStyleClass().add("card-seat");
        seat.setWrapText(true);
        cardSeatLabels[companyId] = seat;

        VBox content = new VBox(4, name, style, passive, seat);
        content.setAlignment(Pos.CENTER_LEFT);
        Button card = new Button();
        card.setGraphic(content);
        card.getStyleClass().add("company-card");
        card.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        card.setOnAction(e -> onCardClicked(companyId));
        companyCards[companyId] = card;
        return card;
    }

    private Button buildRandomCard() {
        Label name = new Label("隨機分配空位");
        name.getStyleClass().add("card-name");
        name.setStyle("-fx-text-fill: " + ACCENT + ";");
        Label hint = new Label("由伺服器隨機指派一個空位或 AI 託管席次，適合快速開局。");
        hint.getStyleClass().add("card-passive");
        hint.setWrapText(true);
        Label seat = new Label("▷ 快速加入");
        seat.getStyleClass().add("card-seat");
        seat.setStyle("-fx-text-fill: " + ACCENT + ";");
        VBox content = new VBox(4, name, hint, seat);
        content.setAlignment(Pos.CENTER_LEFT);
        Button card = new Button();
        card.setGraphic(content);
        card.getStyleClass().add("company-card");
        card.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        card.setOnAction(e -> onCardClicked(-1));
        return card;
    }

    /** 被動加成文字：依 GameConfig 係數產生，規格專屬效果（輿情／效用）另行標註。 */
    private static String passiveText(int companyId) {
        List<String> parts = new ArrayList<>();
        if (GameConfig.PROMO_BONUS[companyId] > 0.001) {
            parts.add(String.format("宣傳轉化 +%d%%",
                    Math.round(GameConfig.PROMO_BONUS[companyId] * 100)));
        }
        if (GameConfig.QUALITY_BONUS[companyId] > 0.001) {
            parts.add(String.format("製作水準 +%d%%",
                    Math.round(GameConfig.QUALITY_BONUS[companyId] * 100)));
        }
        if (GameConfig.REV_BONUS[companyId] > 0.001) {
            parts.add(String.format("營收 +%d%%",
                    Math.round(GameConfig.REV_BONUS[companyId] * 100)));
        }
        if (GameConfig.COST_RATE[companyId] < 0.999) {
            parts.add(String.format("製作費減免 %d%%",
                    Math.round((1.0 - GameConfig.COST_RATE[companyId]) * 100)));
        }
        if (GameConfig.VOL_MULT[companyId] > 1.001) {
            parts.add(String.format("社群波動 %.1f×", GameConfig.VOL_MULT[companyId]));
        }
        if (GameConfig.LOYALTY_MIN[companyId] > 0.001) {
            parts.add(String.format("忠誠樓板 %.2f", GameConfig.LOYALTY_MIN[companyId]));
        }
        // 規格 §3.2 中無法由上述係數表達的專屬效果
        switch (companyId) {
            case 2 -> parts.add("負面輿情衝擊減半");
            case 5 -> parts.add(String.format("正面輿情 %.2f×，%.0f%% 機率第二話題",
                    GameConfig.CJ_NEWS_MULT, GameConfig.CJ_SECOND_TOPIC_PROB * 100));
            case 7 -> parts.add("世巡策略額外營收 +6%");
            case 10 -> parts.add(String.format("路人粉額外效用 +%.2f",
                    GameConfig.extraUtility(10, 1)));
            default -> {
            }
        }
        return parts.isEmpty() ? "無專屬加成" : String.join(" · ", parts);
    }

    private void refreshLobbyCards() {
        boolean busy = connecting || joining;
        boolean anyJoinable = false;
        for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
            Label seat = cardSeatLabels[i];
            Button card = companyCards[i];
            if (seat == null || card == null) {
                continue;
            }
            switch (seatType[i]) {
                case 1 -> {
                    String who = playerNames[i] == null || playerNames[i].isEmpty()
                            ? "真人" : playerNames[i];
                    seat.setText("● 真人操盤中：" + who);
                    seat.setStyle("-fx-text-fill: " + BAD + ";");
                    card.setDisable(true);
                }
                case 2 -> {
                    seat.setText("◐ AI 託管中，可搶位");
                    seat.setStyle("-fx-text-fill: " + WARN + ";");
                    card.setDisable(busy);
                    anyJoinable = true;
                }
                default -> {
                    seat.setText("○ 空位可選");
                    seat.setStyle("-fx-text-fill: " + GOOD + ";");
                    card.setDisable(busy);
                    anyJoinable = true;
                }
            }
        }
        if (randomCard != null) {
            // 已知 11 席全被真人佔用時停用隨機卡，避免送出必失敗的 JOIN。
            randomCard.setDisable(busy || (client.isConnected() && !anyJoinable));
        }
        connectButton.setDisable(busy);
    }

    private void setStatus(String text, String colorCss) {
        statusLabel.setText(text);
        statusLabel.setStyle("-fx-text-fill: " + colorCss + ";");
        statusLight.setStyle("-fx-text-fill: " + colorCss + "; -fx-font-size: 16px;"
                + " -fx-font-weight: bold;");
    }

    // =====================================================================
    // 戰情室
    // =====================================================================

    private Node buildWarRoom() {
        BorderPane war = new BorderPane();
        war.setPadding(new Insets(10, 12, 10, 12));
        Node north = buildWarNorth();
        Node center = buildWarCenter();
        Node east = buildWarEast();
        Node west = buildWarWest();
        Node south = buildWarSouth();
        war.setTop(north);
        war.setCenter(center);
        war.setRight(east);
        war.setLeft(west);
        war.setBottom(south);
        BorderPane.setMargin(north, new Insets(0, 0, 8, 0));
        BorderPane.setMargin(east, new Insets(0, 0, 0, 8));
        BorderPane.setMargin(west, new Insets(0, 8, 0, 0));
        BorderPane.setMargin(south, new Insets(8, 0, 0, 0));
        return war;
    }

    private Node buildWarNorth() {
        roundLabel.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");
        countdownBar.setPrefWidth(190);
        countdownBar.setPrefHeight(16);
        countdownLabel.getStyleClass().add("muted-label");
        countdownLabel.setPrefWidth(150);
        modeButton.setOnAction(e -> onModeButtonClicked());
        modeLabel.getStyleClass().add("muted-label");
        computeLabel.getStyleClass().add("muted-label");
        fanLabel.getStyleClass().add("muted-label");

        // FlowPane 換行而非截斷：視窗縮到最小寬時狀態列仍完整可見。
        FlowPane row = new FlowPane(12, 4, roundLabel, countdownBar, countdownLabel,
                modeButton, modeLabel, computeLabel, fanLabel);
        row.setAlignment(Pos.CENTER_LEFT);
        VBox north = new VBox(4, row, marquee);
        updateModeControl();
        return north;
    }

    private Node buildWarCenter() {
        ownCompanyLabel.setStyle("-fx-font-size: 15px; -fx-font-weight: bold;");
        top5Check.setOnAction(e -> refreshChart());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox bar = new HBox(8, ownCompanyLabel, spacer, top5Check);
        bar.setAlignment(Pos.CENTER_LEFT);
        ownInfoLabel.getStyleClass().add("muted-label");
        ownInfoLabel.setStyle("-fx-font-size: 12px;");
        chart.setStyle("-fx-border-color: #333845; -fx-border-width: 1;");
        VBox center = new VBox(2, bar, ownInfoLabel, chart);
        VBox.setVgrow(chart, Priority.ALWAYS);
        return center;
    }

    private Node buildWarEast() {
        table.setPlaceholder(new Label("尚無財報資料"));
        table.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldRow, newRow) -> chart.setHighlightedCompanyId(
                        newRow == null ? -1 : newRow.companyId()));
        TableColumn<LeaderRow, String> rankCol = textColumn("名次", 38,
                r -> "#" + r.rank());
        TableColumn<LeaderRow, String> companyCol = textColumn("公司", 126,
                LeaderRow::company);
        companyCol.getStyleClass().add("left-column");
        TableColumn<LeaderRow, String> operatorCol = textColumn("操盤者", 82,
                LeaderRow::operator);
        TableColumn<LeaderRow, String> priceCol = textColumn("股價", 60,
                LeaderRow::price);
        TableColumn<LeaderRow, String> changeCol = textColumn("漲跌幅", 66,
                LeaderRow::change);
        TableColumn<LeaderRow, String> cashCol = textColumn("現金 (M)", 66,
                LeaderRow::cash);
        // 漲跌紅綠（台股慣例：紅漲綠跌）
        changeCol.setCellFactory(col -> new TableCell<>() {
            @Override
            protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                getStyleClass().removeAll("up-cell", "down-cell", "flat-cell");
                if (empty || value == null) {
                    setText(null);
                    return;
                }
                setText(value);
                LeaderRow row = getTableRow() == null ? null : getTableRow().getItem();
                double pct = row == null ? 0.0 : row.changePct();
                getStyleClass().add(pct > 0 ? "up-cell" : pct < 0 ? "down-cell" : "flat-cell");
            }
        });
        companyCol.setCellFactory(col -> leftCell());
        operatorCol.setCellFactory(col -> leftCell());
        table.getColumns().addAll(
                List.of(rankCol, companyCol, operatorCol, priceCol, changeCol, cashCol));
        // 欄寬依比例填滿表格寬度，不出現水平捲軸截斷現金欄。
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS);
        // 名次已依股價排序，停用表頭重排以免名次與列序不一致。
        table.getColumns().forEach(c -> c.setSortable(false));
        table.setRowFactory(tv -> new TableRow<>() {
            @Override
            protected void updateItem(LeaderRow row, boolean empty) {
                super.updateItem(row, empty);
                getStyleClass().remove("own-row");
                if (!empty && row != null && row.companyId() == assignedId) {
                    getStyleClass().add("own-row");
                    setStyle("-fx-font-weight: bold;");
                } else {
                    setStyle("");
                }
            }
        });

        Label header = panelHeader("財報排行榜（依股價排序）");
        VBox east = new VBox(6, header, table);
        east.getStyleClass().add("panel-box");
        east.setPrefWidth(430);
        VBox.setVgrow(table, Priority.ALWAYS);
        return east;
    }

    private static TableCell<LeaderRow, String> leftCell() {
        return new TableCell<>() {
            @Override
            protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                if (!getStyleClass().contains("left-cell")) {
                    getStyleClass().add("left-cell");
                }
                setText(empty ? null : value);
            }
        };
    }

    private static TableColumn<LeaderRow, String> textColumn(
            String title, double width,
            java.util.function.Function<LeaderRow, String> extractor) {
        TableColumn<LeaderRow, String> col = new TableColumn<>(title);
        col.setPrefWidth(width);
        col.setCellValueFactory(cell ->
                new javafx.beans.property.SimpleStringProperty(
                        extractor.apply(cell.getValue())));
        return col;
    }

    private Node buildWarWest() {
        chatArea.setEditable(false);
        chatArea.setWrapText(true);
        chatField.setPromptText("輸入訊息，Enter 送出");
        chatField.setOnAction(e -> sendChatFromInput());
        Button send = new Button("送出");
        // 最小視窗寬度下輸入框可縮、按鈕文字不可被壓成省略號。
        send.setMinWidth(Region.USE_PREF_SIZE);
        chatField.setMinWidth(0);
        send.setOnAction(e -> sendChatFromInput());
        HBox inputRow = new HBox(6, chatField, send);
        HBox.setHgrow(chatField, Priority.ALWAYS);

        Label header = panelHeader("社長聊天室");
        VBox west = new VBox(6, header, chatArea, inputRow);
        west.getStyleClass().add("panel-box");
        west.setPrefWidth(230);
        VBox.setVgrow(chatArea, Priority.ALWAYS);
        return west;
    }

    private Node buildWarSouth() {
        configureSlider(budgetSlider);
        configureSlider(qualitySlider);
        budgetSlider.valueProperty().addListener((obs, o, n) -> onDecisionUiChanged());
        qualitySlider.valueProperty().addListener((obs, o, n) -> onDecisionUiChanged());
        budgetValueLabel.setPrefWidth(80);
        qualityValueLabel.setPrefWidth(80);

        ToggleGroup group = new ToggleGroup();
        FlowPane strategies = new FlowPane(10, 4);
        for (int i = 0; i < strategyButtons.length; i++) {
            RadioButton rb = new RadioButton(String.format("%s（品質費 %.2fx）",
                    GameConfig.STRATEGY_NAMES[i], GameConfig.STRAT_COST_MULT[i]));
            rb.setToggleGroup(group);
            rb.setStyle("-fx-font-size: 12px;");
            double[] util = GameConfig.STRATEGY_UTILITY[i];
            rb.setTooltip(new Tooltip(String.format(
                    "%s 受眾效用：死忠 %+.2f｜路人 %+.2f｜海外 %+.2f",
                    GameConfig.STRATEGY_NAMES[i], util[0], util[1], util[2])));
            rb.setOnAction(e -> { refreshOwnInfo(); onDecisionUiChanged(); });
            strategyButtons[i] = rb;
            strategies.getChildren().add(rb);
        }
        strategyButtons[0].setSelected(true);

        ecoCheck.getStyleClass().add("eco-check");
        ecoCheck.setOnAction(e -> {
            updateDecisionControlsEnabled();
            onDecisionUiChanged();
        });

        ackLabel.getStyleClass().add("muted-label");
        ackLabel.setStyle("-fx-font-size: 12px;");
        transientLabel.setStyle("-fx-text-fill: " + WARN + "; -fx-font-size: 12px;");
        submitButton.getStyleClass().add("submit-button");
        submitButton.setOnAction(e -> {
            debounceTimer.stop();
            submitDecision();
        });

        GridPane grid = new GridPane();
        grid.setHgap(6);
        grid.setVgap(3);
        ColumnConstraints labelCol = new ColumnConstraints();
        ColumnConstraints mainCol = new ColumnConstraints();
        mainCol.setHgrow(Priority.ALWAYS);
        ColumnConstraints valueCol = new ColumnConstraints();
        grid.getColumnConstraints().addAll(labelCol, mainCol, valueCol);

        grid.add(fieldLabel("宣傳預算"), 0, 0);
        grid.add(budgetSlider, 1, 0);
        grid.add(budgetValueLabel, 2, 0);
        grid.add(fieldLabel("製作水準"), 0, 1);
        grid.add(qualitySlider, 1, 1);
        grid.add(qualityValueLabel, 2, 1);
        grid.add(fieldLabel("回歸策略"), 0, 2);
        grid.add(strategies, 1, 2);
        grid.add(ecoCheck, 2, 2);

        FlowPane statusRow = new FlowPane(14, 2, costLabel, ackLabel, transientLabel);
        statusRow.setAlignment(Pos.CENTER_LEFT);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        returnLobbyButton.setTooltip(new Tooltip("釋放席次（AI 接管）回到大廳，連線保留"));
        returnLobbyButton.setOnAction(e -> confirmReturnLobby());
        soundCheck.setTooltip(new Tooltip("倒數最後 3 秒與結算完成提示音（預設關）"));
        HBox bottomRow = new HBox(8, statusRow, spacer, soundCheck,
                returnLobbyButton, submitButton);
        bottomRow.setAlignment(Pos.CENTER_LEFT);

        Label header = panelHeader("回歸策略操作台（變更後 200ms 自動送出）");
        VBox south = new VBox(3, header, grid, bottomRow);
        south.getStyleClass().add("panel-box");
        return south;
    }

    private static void configureSlider(Slider slider) {
        slider.setMajorTickUnit(1);
        slider.setMinorTickCount(0);
        slider.setSnapToTicks(true);
        slider.setBlockIncrement(10);
    }

    private static Label fieldLabel(String text) {
        Label label = new Label(text);
        label.getStyleClass().add("muted-label");
        return label;
    }

    private static Label panelHeader(String text) {
        Label label = new Label(text);
        label.getStyleClass().add("panel-header");
        return label;
    }

    /** 新聞跑馬燈：AnimationTimer 捲動 headline，僅在戰情室可見時運轉。 */
    private static final class MarqueePane extends Pane {
        private final Label label = new Label("等待市場快訊…");
        private final AnimationTimer timer;
        private double offset;
        private double textWidth;
        private long lastNanos;

        MarqueePane() {
            getStyleClass().add("marquee");
            setPrefHeight(28);
            setMinHeight(28);
            label.getStyleClass().add("marquee-label");
            getChildren().add(label);
            Rectangle clip = new Rectangle();
            clip.widthProperty().bind(widthProperty());
            clip.heightProperty().bind(heightProperty());
            setClip(clip);
            timer = new AnimationTimer() {
                @Override
                public void handle(long now) {
                    if (lastNanos == 0) {
                        lastNanos = now;
                        return;
                    }
                    double seconds = (now - lastNanos) / 1_000_000_000.0;
                    lastNanos = now;
                    offset -= 70 * seconds; // 約 70px/秒
                    if (offset < -textWidth) {
                        offset = getWidth();
                    }
                    label.setLayoutX(offset);
                }
            };
        }

        void setHeadline(String headline) {
            label.setText(headline);
            Text measure = new Text(headline);
            measure.setFont(Font.font(label.getFont().getFamily(),
                    javafx.scene.text.FontWeight.BOLD, 13));
            textWidth = measure.getLayoutBounds().getWidth();
            offset = getWidth();
            label.setLayoutX(offset);
            label.setLayoutY(5);
        }

        void startScrolling() {
            lastNanos = 0;
            timer.start();
        }

        void stopScrolling() {
            timer.stop();
        }

        @Override
        protected void layoutChildren() {
            // Pane 不自動 resize 子節點，須手動給 label 尺寸否則文字不顯示。
            label.resize(label.prefWidth(-1), label.prefHeight(-1));
            label.setLayoutY(Math.max(0, (getHeight() - label.getHeight()) / 2));
        }
    }

    // =====================================================================
    // 連線與加入
    // =====================================================================

    private void onCardClicked(int companyId) {
        if (inWarRoom || connecting || joining) {
            return;
        }
        if (companyId >= 0 && client.isConnected() && seatType[companyId] == 1) {
            // 已知被真人佔用時本地提示即可；競態下伺服器仍會回 ERR_SEAT_TAKEN。
            setStatus("該席次已被真人玩家佔用，請選擇空位或 AI 託管席次", WARN);
            return;
        }
        connectThen(companyId);
    }

    /**
     * 連線（若尚未連線，或位址已變更）後 optionally 送 JOIN。
     * joinCompanyId 為 null 表示僅連線查看席次；-1 表示隨機分配。
     * connect 為阻塞呼叫，放在背景執行緒，結果回 FX 執行緒處理。
     */
    private void connectThen(Integer joinCompanyId) {
        if (connecting || joining) {
            return;
        }
        String host = hostField.getText() == null ? "" : hostField.getText().trim();
        String name = sanitizeName(nameField.getText());
        int port;
        try {
            port = Integer.parseInt(
                    portField.getText() == null ? "" : portField.getText().trim());
        } catch (NumberFormatException e) {
            port = -1;
        }
        if (host.isEmpty() || port < 1 || port > 65535 || name.isEmpty()) {
            showAlert(Alert.AlertType.WARNING, "輸入不完整",
                    "請確認伺服器 IP、Port（1–65535）與社長暱稱皆已正確填寫。");
            return;
        }
        myName = name;
        if (!name.equals(nameField.getText())) {
            nameField.setText(name);
        }

        if (client.isConnected()) {
            if (host.equals(connectedHost) && port == connectedPort) {
                if (joinCompanyId != null) {
                    doJoin(joinCompanyId);
                } else {
                    setStatus("已連線，請點選公司卡片加入", GOOD);
                }
                return;
            }
            // 位址已變更：舊連線的席次狀態不再可信，斷開重連新位址，
            // 避免改了 IP 卻默默加入舊伺服器。
            client.close();
            connectedHost = null;
            connectedPort = -1;
            clearSeatState();
            refreshLobbyCards();
        }

        connecting = true;
        refreshLobbyCards();
        setStatus("連線中：" + host + ":" + port + " …", WARN);
        final int connectPort = port;
        Thread thread = new Thread(() -> {
            try {
                client.connect(host, connectPort);
                Platform.runLater(() -> {
                    connecting = false;
                    if (!client.isConnected()) {
                        joining = false;
                        refreshLobbyCards();
                        setStatus("連線已中斷，請重新連線", BAD);
                        return;
                    }
                    connectedHost = host;
                    connectedPort = connectPort;
                    refreshLobbyCards();
                    if (joinCompanyId != null) {
                        doJoin(joinCompanyId);
                    } else {
                        setStatus("已連線，請點選公司卡片加入", GOOD);
                    }
                });
            } catch (IOException e) {
                Platform.runLater(() -> {
                    connecting = false;
                    joining = false;
                    refreshLobbyCards();
                    setStatus("連線失敗：" + e.getMessage(), BAD);
                    showAlert(Alert.AlertType.ERROR, "連線失敗",
                            "無法連線至 " + host + ":" + connectPort + "\n" + e.getMessage());
                });
            }
        }, "client-connect");
        thread.setDaemon(true);
        thread.start();
    }

    private void doJoin(int companyId) {
        joining = true;
        refreshLobbyCards();
        setStatus(companyId == Protocol.SPECTATOR_ID ? "進入觀戰中…"
                : companyId < 0 ? "隨機分配席次中…"
                : "加入 " + companyName(companyId) + " 中…", WARN);
        if (!client.join(companyId, myName)) {
            joining = false;
            refreshLobbyCards();
            setStatus("加入送出失敗，連線可能已中斷，請重新連線", BAD);
        }
    }

    /**
     * 暱稱清理：去控制字元、截斷至 20 個 code point 且 modified UTF-8
     * &le; 64B（規格上限），不切斷 surrogate pair。
     */
    private static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int codePoints = 0;
        int bytes = 0;
        for (int i = 0; i < raw.length() && codePoints < 20;) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp <= 0x1F || cp == 0x7F) {
                continue;
            }
            int cpBytes = modifiedUtf8Bytes(cp);
            if (bytes + cpBytes > 64) {
                break;
            }
            sb.appendCodePoint(cp);
            codePoints++;
            bytes += cpBytes;
        }
        return sb.toString().trim();
    }

    /** modified UTF-8 位元組數（與 DataOutput.writeUTF 一致：surrogate 各 3B）。 */
    private static int modifiedUtf8Bytes(int codePoint) {
        if (codePoint >= 0x01 && codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        return codePoint <= 0xFFFF ? 3 : 6;
    }

    private static int modifiedUtf8Length(String text) {
        int bytes = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            bytes += modifiedUtf8Bytes(cp);
        }
        return bytes;
    }

    private void clearSeatState() {
        Arrays.fill(seatType, (byte) 0);
        Arrays.fill(playerNames, "");
        hostId = -1;
    }

    private void backToLobby(String status, String colorCss) {
        inWarRoom = false;
        assignedId = -1;
        isHost = false;
        joining = false;
        connecting = false;
        gameOver = false;
        pendingAck = null;
        decisionDirty = false;
        ackTimeoutTimer.stop();
        countdownTimer.stop();
        debounceTimer.stop();
        retryTimer.stop();
        marquee.stopScrolling();
        if (!client.isConnected()) {
            connectedHost = null;
            connectedPort = -1;
            clearSeatState();
        }
        warPane.setVisible(false);
        lobbyPane.setVisible(true);
        setStatus(status, colorCss);
        refreshLobbyCards();
    }

    // =====================================================================
    // 決策送出（debounce + 本地限頻 + 一筆在途 ACK）
    // =====================================================================

    private double currentBudget() {
        return Math.round(budgetSlider.getValue()) / 10.0;
    }

    private double currentQuality() {
        return Math.round(qualitySlider.getValue()) / 10.0;
    }

    private int selectedStrategy() {
        for (int i = 0; i < strategyButtons.length; i++) {
            if (strategyButtons[i].isSelected()) {
                return i;
            }
        }
        return 0;
    }

    private void onDecisionUiChanged() {
        if (suppressDecisionEvents) {
            return;
        }
        refreshDecisionLabels();
        refreshCostLabel();
        ackLabel.setText("");
        if (assignedId >= 0 && inWarRoom && !gameOver) {
            debounceTimer.playFromStart();
        }
    }

    /**
     * 立即送出目前決策。已有未確認決策在途時只標記 dirty，
     * 待 ACK（或逾時重同步）後送出最新值，確保 ACK 對照不錯位；
     * 受本地限頻擋下時排程重試（值以重試當下 UI 為準）。
     */
    private void submitDecision() {
        if (assignedId < 0 || !inWarRoom || gameOver) {
            return;
        }
        if (!client.isConnected()) {
            showTransient("尚未連線，決策未送出");
            return;
        }
        if (pendingAck != null) {
            decisionDirty = true;
            return;
        }
        if (!acquireDecisionPermit()) {
            retryTimer.playFromStart();
            return;
        }
        boolean eco = ecoCheck.isSelected();
        float budget = eco ? 0.0f : (float) currentBudget();
        float quality = eco ? 0.0f : (float) currentQuality();
        if (!client.sendDecision(assignedId, budget, quality, selectedStrategy(),
                eco ? 1 : 0)) {
            showTransient("決策送出失敗，連線可能已中斷");
            return;
        }
        pendingAck = new SentDecision(budget, quality, eco);
        decisionDirty = false;
        ackTimeoutTimer.playFromStart();
        ackLabel.setStyle("-fx-text-fill: " + MUTED + "; -fx-font-size: 12px;");
        ackLabel.setText("等待伺服器確認…");
    }

    /** ACK 逾時：該筆可能被拒（限頻／參數錯誤）或遺失，清除在途狀態並重送最新值。 */
    private void onAckTimeout() {
        if (pendingAck == null) {
            return;
        }
        pendingAck = null;
        if (decisionDirty) {
            submitDecision();
        } else if (inWarRoom && !gameOver) {
            ackLabel.setStyle("-fx-text-fill: " + WARN + "; -fx-font-size: 12px;");
            ackLabel.setText("決策確認逾時，變更滑桿或按提交可重送");
        }
    }

    /** 本地限頻：滑動視窗每秒至多 10 次（伺服器 per-connection 上限）。 */
    private boolean acquireDecisionPermit() {
        long now = System.currentTimeMillis();
        while (!decisionSendTimes.isEmpty()
                && decisionSendTimes.peekFirst() <= now - 1000) {
            decisionSendTimes.pollFirst();
        }
        if (decisionSendTimes.size() >= MAX_DECISIONS_PER_SECOND) {
            return false;
        }
        decisionSendTimes.addLast(now);
        return true;
    }

    private void updateDecisionControlsEnabled() {
        boolean spectator = assignedId == Protocol.SPECTATOR_ID;
        boolean enabled = !ecoCheck.isSelected() && !gameOver && !spectator;
        budgetSlider.setDisable(!enabled);
        qualitySlider.setDisable(!enabled);
        for (RadioButton rb : strategyButtons) {
            rb.setDisable(!enabled);
        }
        ecoCheck.setDisable(gameOver || spectator);
        submitButton.setDisable(gameOver || spectator);
        chatField.setDisable(spectator);
    }

    /** 快捷鍵：1–4 策略、E 休團、Enter（非聊天框）提交。觀戰／大廳不生效。 */
    private void onShortcutKey(KeyEvent e) {
        if (!inWarRoom || assignedId < 0 || gameOver) {
            return;
        }
        if (e.getTarget() instanceof TextField) {
            return;
        }
        switch (e.getCode()) {
            case DIGIT1, DIGIT2, DIGIT3, DIGIT4 -> {
                int idx = e.getCode().ordinal() - KeyCode.DIGIT1.ordinal();
                if (idx >= 0 && idx < strategyButtons.length
                        && strategyButtons[idx] != null) {
                    strategyButtons[idx].setSelected(true);
                    refreshOwnInfo();
                    onDecisionUiChanged();
                    e.consume();
                }
            }
            case E -> {
                ecoCheck.setSelected(!ecoCheck.isSelected());
                updateDecisionControlsEnabled();
                onDecisionUiChanged();
                e.consume();
            }
            case ENTER -> {
                debounceTimer.stop();
                submitDecision();
                e.consume();
            }
            default -> {
            }
        }
    }

    private void confirmReturnLobby() {
        if (!inWarRoom) {
            return;
        }
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                assignedId == Protocol.SPECTATOR_ID
                        ? "結束觀戰回到大廳？"
                        : "返回大廳？你的席次將由 AI 接管，可再重新加入。",
                ButtonType.OK, ButtonType.CANCEL);
        confirm.setTitle("返回大廳");
        confirm.setHeaderText(null);
        confirm.initOwner(stage);
        styleDialog(confirm);
        alertShowing++;
        try {
            if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) {
                return;
            }
        } finally {
            alertShowing--;
        }
        if (client.isConnected() && !client.leave()) {
            showTransient("返回大廳送出失敗，連線可能已中斷");
            return;
        }
        backToLobby("已返回大廳，請選擇公司或觀戰", ACCENT);
    }

    /** 提示音：javax.sound 合成短音，預設關；無音效裝置靜默略過。 */
    private void beep(int freqHz, int millis) {
        if (!soundCheck.isSelected()) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                javax.sound.sampled.AudioFormat format =
                        new javax.sound.sampled.AudioFormat(44100f, 8, 1, true, false);
                try (javax.sound.sampled.SourceDataLine line =
                             javax.sound.sampled.AudioSystem.getSourceDataLine(format)) {
                    line.open(format);
                    line.start();
                    int samples = 44100 * millis / 1000;
                    byte[] buf = new byte[samples];
                    for (int i = 0; i < samples; i++) {
                        buf[i] = (byte) (Math.sin(2 * Math.PI * freqHz * i / 44100.0) * 60);
                    }
                    line.write(buf, 0, buf.length);
                    line.drain();
                }
            } catch (Exception ignored) {
                // 無音效裝置／被占用：提示音為選配，不影響遊戲。
            }
        }, "warroom-beep");
        t.setDaemon(true);
        t.start();
    }

    private void refreshDecisionLabels() {
        budgetValueLabel.setText(String.format("%.1f M", currentBudget()));
        qualityValueLabel.setText(String.format("%.1f", currentQuality()));
    }

    private void refreshCostLabel() {
        if (ecoCheck.isSelected()) {
            costLabel.setStyle("-fx-text-fill: " + WARN + ";");
            costLabel.setText(String.format("預估總成本：%.1f M（休團維持費）",
                    GameConfig.ECO_OPEX));
            return;
        }
        int company = assignedId >= 0 ? assignedId : 0;
        double qualityCost = GameConfig.qualityCost(
                company, currentQuality(), selectedStrategy());
        double total = currentBudget() + qualityCost;
        double myCash = assignedId >= 0 ? cash[assignedId] : GameConfig.INITIAL_CASH;
        String text = String.format("預估總成本：%.1f M（預算 %.1f + 製作費 %.1f）",
                total, currentBudget(), qualityCost);
        String color = "#E8EAF0";
        if (myCash < 5.0) {
            color = BAD;
            text += "　現金低於 5M，將強制財務重整";
        } else if (total > myCash) {
            color = BAD;
            text += String.format("　超過現金 %.1f M，伺服器將裁剪", myCash);
        } else if (total < GameConfig.ECO_OPEX) {
            color = WARN;
            text += String.format("　低於成本地板 %.0f M，將以地板計費",
                    GameConfig.ECO_OPEX);
        }
        costLabel.setStyle("-fx-text-fill: " + color + ";");
        costLabel.setText(text);
    }

    // =====================================================================
    // 戰情室顯示更新
    // =====================================================================

    /** 自家被動徽章（數值直讀 GameConfig）＋上回合收支摘要（tick 資料推導）。 */
    private void refreshOwnInfo() {
        if (assignedId == Protocol.SPECTATOR_ID) {
            ownInfoLabel.setText("觀戰中：走勢圖可 hover 檢視、點排行榜聯動高亮");
            return;
        }
        if (assignedId < 0) {
            ownInfoLabel.setText("");
            return;
        }
        List<String> badges = new ArrayList<>();
        badges.add(COMPANY_STYLES[assignedId]);
        if (GameConfig.PROMO_BONUS[assignedId] != 0) {
            badges.add(String.format("宣傳 %+.2f", GameConfig.PROMO_BONUS[assignedId]));
        }
        if (GameConfig.QUALITY_BONUS[assignedId] != 0) {
            badges.add(String.format("製作 %+.2f", GameConfig.QUALITY_BONUS[assignedId]));
        }
        double revBonus = GameConfig.revBonus(assignedId, selectedStrategy());
        if (revBonus != 0) {
            badges.add(String.format("營收 %+.0f%%", revBonus * 100));
        }
        if (GameConfig.COST_RATE[assignedId] != 1.0) {
            badges.add(String.format("製作費率 %.2f", GameConfig.COST_RATE[assignedId]));
        }
        if (GameConfig.VOL_MULT[assignedId] != 1.0) {
            badges.add(String.format("波動 ×%.2f", GameConfig.VOL_MULT[assignedId]));
        }
        if (GameConfig.LOYALTY_MIN[assignedId] != 0) {
            badges.add(String.format("忠誠樓板 %.2f", GameConfig.LOYALTY_MIN[assignedId]));
        }
        if (assignedId == 5) {
            badges.add("正面輿情加成＋第二話題");
        }
        if (assignedId == 2) {
            badges.add("負面輿情減半");
        }
        if (GameConfig.extraUtility(assignedId, 1) != 0) {
            badges.add(String.format("路人效用 %+.2f", GameConfig.extraUtility(assignedId, 1)));
        }
        String text = "被動：" + String.join("｜", badges);
        if (lastSummary != null) {
            text += "　" + lastSummary;
        }
        ownInfoLabel.setText(text);
    }

    private void refreshChart() {
        chart.setData(priceHistory, assignedId, top5Check.isSelected());
    }

    private void refreshTable() {
        Integer[] order = new Integer[GameConfig.NUM_COMPANIES];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> {
            int cmp = Float.compare(prices[b], prices[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });

        float[] prev = priceHistory.size() >= 2
                ? priceHistory.get(priceHistory.size() - 2) : null;
        List<LeaderRow> rows = new ArrayList<>(order.length);
        for (int rank = 0; rank < order.length; rank++) {
            int id = order[rank];
            double changePct = 0.0;
            if (prev != null && id < prev.length && prev[id] > 0) {
                changePct = (prices[id] - prev[id]) / prev[id] * 100.0;
            }
            String change = changePct == 0.0 ? "0.00%"
                    : String.format("%+.2f%%", changePct);
            rows.add(new LeaderRow(rank + 1, id, companyName(id), operatorLabel(id),
                    String.format("%.2f", prices[id]), change, changePct,
                    String.format("%.1f", cash[id])));
        }
        table.getItems().setAll(rows);
        table.refresh();
    }

    private String operatorLabel(int companyId) {
        if (companyId < 0 || companyId >= GameConfig.NUM_COMPANIES) {
            return "[AI]";
        }
        if (seatType[companyId] == 1) {
            String name = playerNames[companyId];
            return (name == null || name.isEmpty()) ? "[玩家]" : name;
        }
        return seatType[companyId] == 2 ? "[AI 託管]" : "[AI]";
    }

    private void updateRoundLabel() {
        roundLabel.setText(currentRound <= 0
                ? "等待開局"
                : "Round " + currentRound + " / " + GameConfig.TOTAL_ROUNDS);
    }

    /** remainMs 為剩餘時間、windowMs 為完整窗口，進度條以完整窗口為分母。 */
    private void startCountdown(long remainMs, long windowMs) {
        countdownWindowMs = Math.max(1, Math.max(windowMs, remainMs));
        countdownEndAt = System.currentTimeMillis() + Math.max(0, remainMs);
        countdownBar.getStyleClass().remove("danger");
        countdownTimer.playFromStart();
        tickCountdown();
    }

    private void tickCountdown() {
        long remain = countdownEndAt - System.currentTimeMillis();
        if (remain <= 0) {
            countdownTimer.stop();
            countdownBar.setProgress(0);
            countdownLabel.setText("結算中…");
            return;
        }
        countdownBar.setProgress((double) remain / countdownWindowMs);
        if (remain < 3000) {
            if (!countdownBar.getStyleClass().contains("danger")) {
                countdownBar.getStyleClass().add("danger");
            }
        } else {
            countdownBar.getStyleClass().remove("danger");
        }
        countdownLabel.setText(String.format("決策倒數 %.1f 秒", remain / 1000.0));
        int remainSec = (int) Math.ceil(remain / 1000.0);
        if (remainSec <= 3 && remainSec != lastBeepSecond) {
            lastBeepSecond = remainSec;
            beep(880, 90);
        }
    }

    private void stopCountdown(String label) {
        countdownTimer.stop();
        countdownBar.setProgress(0);
        countdownBar.getStyleClass().remove("danger");
        countdownLabel.setText(label);
    }

    private static String modeName(int mode) {
        return mode == 1 ? "多核" : "單核";
    }

    private void updateModeControl() {
        modeButton.setVisible(isHost);
        modeButton.setManaged(isHost);
        modeLabel.setVisible(!isHost);
        modeLabel.setManaged(!isHost);
        if (isHost) {
            String text = "算力模式：" + modeName(activeMode);
            if (modeSwitchPending && pendingMode != activeMode) {
                text += " → " + modeName(pendingMode) + "（下一回合生效）";
            } else {
                text += "（點擊切換）";
            }
            modeButton.setText(text);
        } else {
            modeLabel.setText("算力模式：" + modeName(activeMode) + "（房主可切換）");
        }
    }

    private void onModeButtonClicked() {
        if (!isHost || !client.isConnected()) {
            return;
        }
        int target = 1 - pendingMode;
        if (!client.sendModeSwitch(target)) {
            showTransient("模式切換送出失敗，連線可能已中斷");
            return;
        }
        pendingMode = target;
        modeSwitchPending = true;
        updateModeControl();
    }

    private void appendChat(String line) {
        String text = chatArea.getText();
        if (text.length() > 30_000) {
            // 以行邊界截斷，避免切在 surrogate pair 或半行中間。
            int cut = text.indexOf('\n', text.length() - 15_000);
            chatArea.setText(cut >= 0 ? text.substring(cut + 1) : "");
        }
        chatArea.appendText(line + "\n");
    }

    private void appendSystem(String message) {
        appendChat("【系統】" + message);
    }

    private void showTransient(String message) {
        transientLabel.setText(message);
        transientTimer.playFromStart();
    }

    private void sendChatFromInput() {
        String text = chatField.getText() == null ? "" : chatField.getText().trim();
        if (text.isEmpty() || assignedId < 0) {
            return;
        }
        if (!client.isConnected()) {
            showTransient("尚未連線，訊息未送出");
            return;
        }
        if (modifiedUtf8Length(text) > MAX_CHAT_BYTES) {
            // 不靜默截斷：保留輸入讓玩家自行縮短。
            showTransient("訊息過長（上限約 170 個中文字），請縮短後再送");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastChatSentAt < MIN_CHAT_INTERVAL_MS) {
            showTransient("操作過於頻繁，請稍候再試");
            return;
        }
        if (!client.sendChat(assignedId, text)) {
            showTransient("訊息送出失敗，連線可能已中斷");
            return;
        }
        lastChatSentAt = now;
        chatField.clear();
        // 伺服器廣播回送後才顯示，避免與回送重複。
    }

    private static String companyName(int companyId) {
        if (companyId >= 0 && companyId < GameConfig.COMPANY_NAMES.length) {
            return GameConfig.COMPANY_NAMES[companyId];
        }
        return "公司#" + companyId;
    }

    private static void copyInto(float[] src, float[] dst) {
        if (src == null) {
            return;
        }
        System.arraycopy(src, 0, dst, 0, Math.min(src.length, dst.length));
    }

    /** 顯示對話框；已有對話框開啟時改以狀態／提示呈現，避免 modal 疊 modal。 */
    private void showAlert(Alert.AlertType type, String title, String content) {
        if (alertShowing > 0) {
            showTransient(title + "：" + content.replace('\n', ' '));
            setStatus(title + "：" + content.replace('\n', ' '), WARN);
            return;
        }
        Alert alert = new Alert(type, content);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.initOwner(stage);
        styleDialog(alert);
        alertShowing++;
        try {
            alert.showAndWait();
        } finally {
            alertShowing--;
        }
    }

    private void styleDialog(Alert alert) {
        alert.getDialogPane().getStylesheets().add(
                getClass().getResource("/warroom.css").toExternalForm());
        if (fontFamily != null) {
            alert.getDialogPane().setStyle(
                    "-fx-font-family: '" + fontFamily + "';");
        }
    }

    // =====================================================================
    // NetworkClient.Listener 回呼（NetworkClient 保證經 FX 執行緒呼叫）
    // =====================================================================

    @Override
    public void onJoinResult(Protocol.JoinResult result) {
        joining = false;
        if (!result.ok() || result.assignedId() < Protocol.SPECTATOR_ID
                || result.assignedId() == -1
                || result.assignedId() >= GameConfig.NUM_COMPANIES) {
            refreshLobbyCards();
            setStatus("加入失敗，請重新選擇公司", BAD);
            return;
        }
        assignedId = result.assignedId();
        isHost = result.isHost();
        if (isHost) {
            hostId = assignedId;
        }
        currentRound = result.round();
        activeMode = result.activeMode();
        pendingMode = activeMode;
        modeSwitchPending = false;
        gameOver = false;
        pendingAck = null;
        decisionDirty = false;
        ackTimeoutTimer.stop();
        copyInto(result.cash(), cash);
        Arrays.fill(revenues, 0.0f);
        lastSummary = null;
        if (assignedId >= 0) {
            seatType[assignedId] = 1;
            playerNames[assignedId] = myName;
        }

        priceHistory.clear();
        if (result.priceHistory() != null) {
            for (float[] row : result.priceHistory()) {
                if (row != null) {
                    priceHistory.add(row.clone());
                }
            }
        }
        if (priceHistory.isEmpty()) {
            float[] initial = new float[GameConfig.NUM_COMPANIES];
            Arrays.fill(initial, (float) GameConfig.INITIAL_PRICE);
            priceHistory.add(initial);
        }
        copyInto(priceHistory.get(priceHistory.size() - 1), prices);

        // 賽季結束展示期中途加入：歷史已滿 13 列且無剩餘決策時間，
        // 直接進入賽季結束狀態鎖定決策台，等 reset 切回大廳。
        if (result.remainMs() <= 0 && currentRound >= GameConfig.TOTAL_ROUNDS
                && priceHistory.size() > GameConfig.TOTAL_ROUNDS) {
            gameOver = true;
        }

        // 決策台預設值：預算 37M（近似均衡基準）、品質 1.5、均衡策略、非休團。
        suppressDecisionEvents = true;
        try {
            double ownCash = assignedId >= 0 ? cash[assignedId]
                    : GameConfig.INITIAL_CASH;
            double maxTenths = Math.max(100, Math.ceil(ownCash * 10));
            budgetSlider.setMax(maxTenths);
            budgetSlider.setValue(Math.round(Math.min(37.0, ownCash) * 10));
            qualitySlider.setValue(15);
            strategyButtons[0].setSelected(true);
            ecoCheck.setSelected(false);
        } finally {
            suppressDecisionEvents = false;
        }
        updateDecisionControlsEnabled();
        ackLabel.setText("");

        if (assignedId == Protocol.SPECTATOR_ID) {
            ownCompanyLabel.setText("觀戰模式（不佔席次）");
            ownCompanyLabel.setStyle("-fx-font-size: 15px; -fx-font-weight: bold;"
                    + " -fx-text-fill: " + ACCENT + ";");
        } else {
            ownCompanyLabel.setText("操盤：" + companyName(assignedId)
                    + (isHost ? "（房主）" : ""));
            ownCompanyLabel.setStyle("-fx-font-size: 15px; -fx-font-weight: bold;"
                    + " -fx-text-fill: " + PriceChartView.colorCss(assignedId) + ";");
        }
        fanLabel.setText(String.format("粉絲規模：%,d", result.fanCount()));
        computeLabel.setText("結算耗時：—");
        updateRoundLabel();
        updateModeControl();
        refreshOwnInfo();
        refreshChart();
        refreshTable();
        refreshDecisionLabels();
        refreshCostLabel();
        refreshLobbyCards();

        inWarRoom = true;
        lobbyPane.setVisible(false);
        warPane.setVisible(true);
        marquee.startScrolling();
        appendSystem(assignedId == Protocol.SPECTATOR_ID
                ? "已進入觀戰模式（決策台與聊天已停用）"
                : "已加入 " + companyName(assignedId)
                        + (isHost ? "，你是房主，可切換單／多核模式" : ""));
        if (gameOver) {
            stopCountdown("賽季結束，等待新賽季…");
        } else if (result.remainMs() > 0) {
            startCountdown(result.remainMs(), GameConfig.DECISION_WINDOW_MS);
        } else {
            stopCountdown(currentRound <= 0 ? "等待開局…" : "結算中…");
        }
        if (currentRound >= 1 && !gameOver && assignedId >= 0) {
            // 中途加入／重連：立即登記目前決策（結算中則由伺服器排入下一回合）。
            submitDecision();
        }
    }

    @Override
    public void onLobbyState(Protocol.LobbyState state) {
        hostId = state.hostCompanyId();
        if (state.seatType() != null) {
            System.arraycopy(state.seatType(), 0, seatType, 0,
                    Math.min(state.seatType().length, seatType.length));
        }
        if (state.playerNames() != null) {
            for (int i = 0; i < Math.min(state.playerNames().length,
                    playerNames.length); i++) {
                playerNames[i] = state.playerNames()[i] == null
                        ? "" : state.playerNames()[i];
            }
        }
        refreshLobbyCards();

        boolean allEmpty = true;
        for (byte seat : seatType) {
            if (seat != 0) {
                allEmpty = false;
                break;
            }
        }
        if (inWarRoom && hostId == -1 && allEmpty) {
            // 新賽季：伺服器清空席次並廣播，保留連線切回大廳重新選公司（§2.3）。
            priceHistory.clear();
            Arrays.fill(cash, (float) GameConfig.INITIAL_CASH);
            Arrays.fill(prices, (float) GameConfig.INITIAL_PRICE);
            currentRound = 0;
            appendSystem("新賽季開始，請重新選擇公司");
            backToLobby("新賽季開始，請重新選擇公司", ACCENT);
            return;
        }
        if (assignedId >= 0) {
            isHost = hostId == assignedId;
            ownCompanyLabel.setText("操盤：" + companyName(assignedId)
                    + (isHost ? "（房主）" : ""));
            updateModeControl();
            refreshTable();
        }
    }

    @Override
    public void onRoundStart(Protocol.RoundStart start) {
        currentRound = start.round();
        // 本回合實際生效模式以封包為準（房主先前切換於此生效，§5.2）。
        activeMode = start.activeMode();
        if (modeSwitchPending && pendingMode == activeMode) {
            modeSwitchPending = false;
        }
        if (!isHost) {
            pendingMode = activeMode;
            modeSwitchPending = false;
        }
        gameOver = false;
        updateDecisionControlsEnabled();
        updateRoundLabel();
        updateModeControl();
        startCountdown(start.windowMs(), start.windowMs());
        if (inWarRoom && assignedId >= 0) {
            // 自動送出目前決策，確保未操作滑桿時也有決策登記；
            // 若上回合有 queuedForNext 決策，滑桿值即為該決策，送出結果一致。
            debounceTimer.stop();
            submitDecision();
        }
    }

    @Override
    public void onDecisionAck(Protocol.DecisionAck ack) {
        SentDecision sent = pendingAck;
        pendingAck = null;
        ackTimeoutTimer.stop();
        String queued = ack.queuedForNext() ? "（下一回合生效）" : "";
        boolean clipped = sent != null && !sent.eco()
                && (Math.abs(ack.clampedBudget() - sent.budget()) > 0.01f
                || Math.abs(ack.clampedQuality() - sent.quality()) > 0.001f);
        if (clipped) {
            ackLabel.setStyle("-fx-text-fill: " + WARN + "; -fx-font-size: 12px;");
            ackLabel.setText(String.format(
                    "伺服器已裁剪：預算 %.1f M／品質 %.2f%s",
                    ack.clampedBudget(), ack.clampedQuality(), queued));
        } else {
            ackLabel.setStyle("-fx-text-fill: " + MUTED + "; -fx-font-size: 12px;");
            ackLabel.setText("決策已接受（Round " + ack.acceptedRound() + "）" + queued);
        }
        if (decisionDirty) {
            submitDecision();
        }
    }

    @Override
    public void onMarketTick(Protocol.MarketTick tick) {
        if (tick.round() < 0 || tick.round() > GameConfig.TOTAL_ROUNDS) {
            return; // 異常回合數不污染走勢歷史索引
        }
        currentRound = tick.round();
        activeMode = tick.activeMode();
        if (!modeSwitchPending) {
            pendingMode = activeMode;
        }
        float prevOwnCash = assignedId >= 0 ? cash[assignedId] : 0f;
        copyInto(tick.cash(), cash);
        copyInto(tick.prices(), prices);
        copyInto(tick.revenues(), revenues);
        if (assignedId >= 0 && tick.round() >= 1) {
            double rev = revenues[assignedId];
            double profit = cash[assignedId] - prevOwnCash;
            double cost = rev - profit;
            lastSummary = String.format("上回合：營收 %.1fM｜成本 %.1fM｜淨利 %+.1fM",
                    rev, Math.max(0, cost), profit);
        }

        // priceHistory 索引即回合數：同步至 tick.round（含缺漏補齊與過長截斷）。
        while (priceHistory.size() > tick.round() + 1) {
            priceHistory.remove(priceHistory.size() - 1);
        }
        while (priceHistory.size() < tick.round()) {
            float[] filler = priceHistory.isEmpty()
                    ? prices.clone()
                    : priceHistory.get(priceHistory.size() - 1).clone();
            priceHistory.add(filler);
        }
        if (priceHistory.size() == tick.round()) {
            priceHistory.add(prices.clone());
        } else {
            priceHistory.set(tick.round(), prices.clone());
        }

        // 現金變動後調整預算滑桿上限；超出現金時夾回（不觸發自動送出）。
        if (assignedId >= 0) {
            suppressDecisionEvents = true;
            try {
                double maxTenths = Math.max(0, Math.ceil(cash[assignedId] * 10));
                budgetSlider.setMax(Math.max(1, maxTenths));
                if (budgetSlider.getValue() > maxTenths) {
                    budgetSlider.setValue(maxTenths);
                }
            } finally {
                suppressDecisionEvents = false;
            }
        }

        updateRoundLabel();
        updateModeControl();
        fanLabel.setText(String.format("粉絲規模：%,d", tick.fanCount()));
        if (tick.round() <= 5) {
            // 前 5 回合 JIT 暖機期，隱藏具體毫秒數（§6 北區）。
            computeLabel.setText("結算耗時：暖機中");
        } else {
            computeLabel.setText(String.format("結算耗時：[%s] %.0f ms",
                    modeName(tick.activeMode()), tick.computeMs()));
        }
        stopCountdown("Round " + tick.round() + " 結算完成");
        refreshOwnInfo();
        refreshChart();
        refreshTable();
        refreshDecisionLabels();
        refreshCostLabel();
    }

    @Override
    public void onNewsEvent(Protocol.NewsEvent news) {
        String headline = news.headline() == null ? "" : news.headline();
        marquee.setHeadline("【快訊】" + headline);
        appendChat("【快訊】" + headline);
    }

    @Override
    public void onChat(Protocol.Chat chat) {
        String message = chat.message() == null ? "" : chat.message();
        if (chat.senderCompanyId() < 0) {
            appendSystem(message);
        } else {
            appendChat("[" + companyName(chat.senderCompanyId()) + "] " + message);
        }
    }

    @Override
    public void onPlayerLeft(Protocol.PlayerLeft left) {
        int companyId = left.companyId();
        if (companyId >= 0 && companyId < GameConfig.NUM_COMPANIES) {
            seatType[companyId] = 2;
            appendSystem(companyName(companyId) + " 的操盤者已離線，AI 接管");
        }
        hostId = left.newHostId();
        boolean wasHost = isHost;
        if (assignedId >= 0) {
            isHost = hostId == assignedId;
            ownCompanyLabel.setText("操盤：" + companyName(assignedId)
                    + (isHost ? "（房主）" : ""));
        }
        if (isHost && !wasHost) {
            appendSystem("你已成為房主，可切換單／多核模式");
            showTransient("你已成為房主");
        }
        updateModeControl();
        refreshTable();
        refreshLobbyCards();
    }

    @Override
    public void onError(Protocol.ErrorPacket error) {
        String reason = error.reason() == null || error.reason().isBlank()
                ? "" : "（" + error.reason() + "）";
        switch (error.errorCode()) {
            case Protocol.ERR_SEAT_TAKEN -> {
                joining = false;
                refreshLobbyCards();
                setStatus("該席次已被真人玩家佔用，請選擇其他公司" + reason, WARN);
                if (!inWarRoom) {
                    showAlert(Alert.AlertType.WARNING, "席次已被佔用",
                            "該席次已被真人玩家佔用，請選擇空位或 AI 託管席次。" + reason);
                }
            }
            case Protocol.ERR_VERSION_MISMATCH -> {
                client.close();
                backToLobby("協定版本不符，連線已關閉", BAD);
                showAlert(Alert.AlertType.ERROR, "版本不符",
                        "協定版本不符，請更新客戶端後再連線。" + reason);
            }
            case Protocol.ERR_NOT_HOST -> {
                isHost = false;
                pendingMode = activeMode;
                modeSwitchPending = false;
                updateModeControl();
                showTransient("僅房主可切換算力模式" + reason);
            }
            case Protocol.ERR_RATE_LIMITED -> showTransient("操作過於頻繁，請稍候再試");
            case Protocol.ERR_SERVER_SHUTDOWN -> {
                client.close();
                backToLobby("伺服器已關閉", BAD);
                showAlert(Alert.AlertType.INFORMATION, "伺服器關閉",
                        "伺服器已關閉。" + reason);
            }
            case Protocol.ERR_SIMULATION_FAILED -> {
                appendSystem("本回合結算異常，已跳過並進入下一回合決策" + reason);
                showTransient("本回合結算異常，已跳過");
            }
            case Protocol.ERR_INVALID_PARAM -> {
                if (inWarRoom) {
                    showTransient("參數錯誤，決策未接受" + reason);
                    appendSystem("參數錯誤" + reason);
                } else {
                    joining = false;
                    refreshLobbyCards();
                    setStatus("參數錯誤" + reason, WARN);
                }
            }
            default -> {
                if (inWarRoom) {
                    showTransient("伺服器錯誤（code " + error.errorCode() + "）" + reason);
                } else {
                    joining = false;
                    refreshLobbyCards();
                    setStatus("伺服器錯誤（code " + error.errorCode() + "）" + reason, WARN);
                }
            }
        }
    }

    @Override
    public void onGameOver(Protocol.GameOver gameOverPacket) {
        if (gameOver) {
            return; // 重複封包不重跳對話框
        }
        gameOver = true;
        debounceTimer.stop();
        retryTimer.stop();
        updateDecisionControlsEnabled();
        stopCountdown("賽季結束");
        StringBuilder sb = new StringBuilder();
        sb.append("【賽季結束 — 最終排名】\n");
        int[] ranked = gameOverPacket.rankedCompanyIds();
        if (ranked != null) {
            for (int rank = 0; rank < ranked.length; rank++) {
                int id = ranked[rank];
                float finalPrice = valueAt(gameOverPacket.finalPrices(), id);
                float cumRev = valueAt(gameOverPacket.cumulativeRevenues(), id);
                sb.append(String.format("#%-2d %-22s 股價 %8.2f　累計營收 %8.1f M　[%s]%s%n",
                        rank + 1, companyName(id), finalPrice, cumRev,
                        operatorLabel(id), id == assignedId ? "　★ 你" : ""));
            }
        }
        sb.append("約 30 秒後自動開新賽季，將切回大廳重新選擇公司。");
        String text = sb.toString();
        for (String line : text.split("\n")) {
            appendChat(line);
        }
        beep(660, 160);
        if (!inWarRoom || alertShowing > 0) {
            return;
        }
        showSettlementDialog(gameOverPacket);
    }

    /** 賽季結算對話框：前三名頒獎卡片＋完整榜單＋CSV 戰報匯出。 */
    private void showSettlementDialog(Protocol.GameOver packet) {
        int[] ranked = packet.rankedCompanyIds() == null
                ? new int[0] : packet.rankedCompanyIds();
        HBox podium = new HBox(10);
        podium.setAlignment(Pos.CENTER);
        String[] medals = {"冠軍", "亞軍", "季軍"};
        for (int rank = 0; rank < Math.min(3, ranked.length); rank++) {
            int id = ranked[rank];
            Label card = new Label(String.format("%s\n%s\n股價 %.2f%s",
                    medals[rank], companyName(id),
                    valueAt(packet.finalPrices(), id),
                    id == assignedId ? "\n★ 你" : ""));
            card.setStyle("-fx-font-size: " + (rank == 0 ? 16 : 14) + "px;"
                    + " -fx-font-weight: bold; -fx-text-fill: "
                    + PriceChartView.colorCss(id) + ";"
                    + " -fx-border-color: #333845; -fx-border-radius: 8;"
                    + " -fx-background-color: #20232C; -fx-background-radius: 8;"
                    + " -fx-padding: 12 18 12 18; -fx-alignment: center;");
            podium.getChildren().add(card);
        }
        record FinalRow(int rank, int companyId, String company, String operator,
                        String price, String cumRev) {
        }
        TableView<FinalRow> finalTable = new TableView<>();
        TableColumn<FinalRow, String> rankCol = new TableColumn<>("名次");
        rankCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(
                "#" + c.getValue().rank()));
        TableColumn<FinalRow, String> companyCol = new TableColumn<>("公司");
        companyCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(
                c.getValue().company()));
        TableColumn<FinalRow, String> operatorCol = new TableColumn<>("操盤者");
        operatorCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(
                c.getValue().operator()));
        TableColumn<FinalRow, String> priceCol = new TableColumn<>("最終股價");
        priceCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(
                c.getValue().price()));
        TableColumn<FinalRow, String> revCol = new TableColumn<>("累計營收 (M)");
        revCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(
                c.getValue().cumRev()));
        finalTable.getColumns().addAll(
                List.of(rankCol, companyCol, operatorCol, priceCol, revCol));
        finalTable.setColumnResizePolicy(
                TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS);
        finalTable.getColumns().forEach(c -> c.setSortable(false));
        for (int rank = 0; rank < ranked.length; rank++) {
            int id = ranked[rank];
            finalTable.getItems().add(new FinalRow(rank + 1, id, companyName(id),
                    operatorLabel(id),
                    String.format("%.2f", valueAt(packet.finalPrices(), id)),
                    String.format("%.1f", valueAt(packet.cumulativeRevenues(), id))));
        }
        finalTable.setRowFactory(tv -> new TableRow<>() {
            @Override
            protected void updateItem(FinalRow row, boolean empty) {
                super.updateItem(row, empty);
                getStyleClass().remove("own-row");
                if (!empty && row != null && row.companyId() == assignedId) {
                    getStyleClass().add("own-row");
                }
            }
        });
        finalTable.setPrefSize(620, 300);
        Button exportButton = new Button("匯出本局 CSV 戰報");
        exportButton.setOnAction(e -> exportCsv(packet));
        Label note = new Label("約 30 秒後自動開新賽季，將切回大廳重新選擇公司。");
        note.getStyleClass().add("muted-label");
        VBox content = new VBox(10, podium, finalTable, exportButton, note);
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("賽季結束 — 最終排名");
        alert.setHeaderText(null);
        alert.getDialogPane().setContent(content);
        alert.setResizable(true);
        alert.initOwner(stage);
        styleDialog(alert);
        alertShowing++;
        try {
            alert.showAndWait();
        } finally {
            alertShowing--;
        }
    }

    /** CSV 戰報：最終榜單＋每回合股價歷史（既有封包資料，UTF-8 BOM 利 Excel）。 */
    private void exportCsv(Protocol.GameOver packet) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("匯出本局 CSV 戰報");
        chooser.setInitialFileName("idol-market-maker-report.csv");
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter("CSV", "*.csv"));
        File file = chooser.showSaveDialog(stage);
        if (file == null) {
            return;
        }
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("rank,companyId,company,operator,finalPrice,cumulativeRevenueM\n");
        int[] ranked = packet.rankedCompanyIds() == null
                ? new int[0] : packet.rankedCompanyIds();
        for (int rank = 0; rank < ranked.length; rank++) {
            int id = ranked[rank];
            sb.append(String.format("%d,%d,%s,%s,%.2f,%.2f%n", rank + 1, id,
                    companyName(id), operatorLabel(id),
                    valueAt(packet.finalPrices(), id),
                    valueAt(packet.cumulativeRevenues(), id)));
        }
        sb.append("\nround");
        for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
            sb.append(',').append(companyName(i));
        }
        sb.append('\n');
        for (int round = 0; round < priceHistory.size(); round++) {
            sb.append(round);
            float[] row = priceHistory.get(round);
            for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
                sb.append(String.format(",%.2f", valueAt(row, i)));
            }
            sb.append('\n');
        }
        try {
            Files.writeString(file.toPath(), sb.toString(), StandardCharsets.UTF_8);
            appendSystem("CSV 戰報已匯出：" + file.getName());
        } catch (IOException e) {
            showTransient("CSV 匯出失敗：" + e.getMessage());
        }
    }

    @Override
    public void onDisconnected(String reason) {
        clearSeatState();
        backToLobby("已斷線：" + reason + "（點選公司卡片可重新連線）", BAD);
    }

    private static float valueAt(float[] values, int index) {
        if (values == null || index < 0 || index >= values.length) {
            return 0.0f;
        }
        return values[index];
    }
}
