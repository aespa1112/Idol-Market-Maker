package com.idolmarketmaker.client;

import com.idolmarketmaker.common.GameConfig;
import com.idolmarketmaker.common.Protocol;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;

/**
 * 《造星操盤手 Idol Market Maker》Swing 戰情室（規格 §6）。
 *
 * <p>CardLayout 雙畫面：連線大廳（3×4 公司卡片）與戰情室
 * （BorderLayout 五區：北回合／倒數／模式／跑馬燈、中走勢圖、東排行榜、
 * 南決策台、西聊天室）。深色金融終端配色，背景 {@code #181A20}。</p>
 *
 * <p>執行緒：{@link NetworkClient} 已將非心跳封包派送至 EDT，
 * 本類別所有 listener 回呼與 UI 更新皆在 EDT；連線（阻塞）另開背景執行緒。
 * 決策送出採 200ms debounce + 本地限頻（每秒 &le; 10 次），
 * 提交按鈕立即送出但仍受限頻保護；每回合 ROUND_START 自動送出目前決策，
 * 確保未操作滑桿時也有決策登記。</p>
 */
public final class WarRoomApp implements NetworkClient.Listener {

    private static final String CARD_LOBBY = "lobby";
    private static final String CARD_WAR = "war";

    private static final Color BG = new Color(0x18, 0x1A, 0x20);
    private static final Color PANEL = new Color(0x1F, 0x22, 0x2B);
    private static final Color PANEL_DARK = new Color(0x16, 0x18, 0x1E);
    private static final Color BORDER = new Color(0x33, 0x38, 0x45);
    private static final Color FG = new Color(0xE8, 0xEA, 0xF0);
    private static final Color MUTED = new Color(0x9A, 0xA0, 0xAE);
    private static final Color ACCENT = new Color(0x4F, 0xC3, 0xF7);
    private static final Color GOOD = new Color(0x66, 0xBB, 0x6A);
    private static final Color BAD = new Color(0xEF, 0x53, 0x50);
    private static final Color WARN = new Color(0xFF, 0xCA, 0x28);
    // 台股慣例：紅漲綠跌
    private static final Color UP = new Color(0xEF, 0x53, 0x50);
    private static final Color DOWN = new Color(0x66, 0xBB, 0x6A);

    /** 11 社定位風格（規格 §3.2），索引即 companyId。 */
    private static final String[] COMPANY_STYLES = {
        "資本擴張型", "製作工藝型", "大眾口碑型", "精品爆發型", "串流生態型",
        "媒體霸權型", "自給創作型", "樂團巡演型", "影視商務型", "聲樂口碑型",
        "雙棲門面型"
    };

    private static final int DEBOUNCE_MS = 200;
    private static final int MAX_DECISIONS_PER_SECOND = 10;
    private static final long MIN_CHAT_INTERVAL_MS = 550; // 伺服器限頻 2 則/秒
    private static final int MAX_CHAT_CHARS = 150;        // modified UTF-8 <= 512B 的安全上限

    /** 已送出決策的紀錄，供 DECISION_ACK 對照裁剪（FIFO 對應伺服器逐筆 ACK）。 */
    private record SentDecision(float budget, float quality, boolean eco) {
    }

    private final NetworkClient client = new NetworkClient(this);
    private final JFrame frame = new JFrame("造星操盤手 Idol Market Maker — 戰情室");
    private final CardLayout cards = new CardLayout();
    private final JPanel root = new JPanel(cards);

    // ---- 大廳元件 ----
    private final JTextField hostField = new JTextField("127.0.0.1", 12);
    private final JTextField portField = new JTextField(String.valueOf(GameConfig.DEFAULT_PORT), 6);
    private final JTextField nameField = new JTextField("社長", 12);
    private final JButton connectButton = new JButton("連線");
    private final JLabel statusLight = new JLabel("●");
    private final JLabel statusLabel = new JLabel("未連線：輸入伺服器位址後，點選公司卡片加入");
    private final JPanel[] companyCards = new JPanel[GameConfig.NUM_COMPANIES];
    private final JLabel[] cardSeatLabels = new JLabel[GameConfig.NUM_COMPANIES];

    // ---- 戰情室元件 ----
    private final JLabel roundLabel = new JLabel("Round – / " + GameConfig.TOTAL_ROUNDS);
    private final JProgressBar countdownBar = new JProgressBar(0, 1000);
    private final JLabel countdownLabel = new JLabel("");
    private final JButton modeButton = new JButton();
    private final JLabel modeLabel = new JLabel();
    private final JLabel computeLabel = new JLabel("結算耗時：—");
    private final JLabel fanLabel = new JLabel("粉絲規模：—");
    private final MarqueePanel marquee = new MarqueePanel();
    private final JLabel ownCompanyLabel = new JLabel("");
    private final JCheckBox top5Check = new JCheckBox("僅顯示前 5 強");
    private final ChartPanel chart = new ChartPanel();
    private final DefaultTableModel tableModel = new DefaultTableModel(
            new String[]{"名次", "公司", "操盤者", "股價", "漲跌幅", "現金 (M)"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable table = new JTable(tableModel);
    private final JTextArea chatArea = new JTextArea();
    private final JTextField chatField = new JTextField();
    private final JSlider budgetSlider = new JSlider(0, 1000, 370);
    private final JLabel budgetValueLabel = new JLabel("");
    private final JSlider qualitySlider = new JSlider(5, 30, 15);
    private final JLabel qualityValueLabel = new JLabel("");
    private final JRadioButton[] strategyButtons =
    new JRadioButton[GameConfig.STRATEGY_NAMES.length];
    private final JCheckBox ecoCheck = new JCheckBox(
            String.format("主動休團（維持費 %.0fM）", GameConfig.ECO_OPEX));
    private final JLabel costLabel = new JLabel("");
    private final JLabel ackLabel = new JLabel("");
    private final JLabel transientLabel = new JLabel("");
    private final JButton submitButton = new JButton("提交決策");

    // ---- 計時器（皆在 EDT 觸發）----
    private final Timer countdownTimer = new Timer(100, e -> tickCountdown());
    private final Timer debounceTimer = new Timer(DEBOUNCE_MS, e -> submitDecision());
    private final Timer retryTimer = new Timer(120, e -> submitDecision());
    private final Timer transientTimer = new Timer(3000, e -> transientLabel.setText(""));

    // ---- 遊戲狀態 ----
    private int assignedId = -1;
    private int hostId = -1;
    private boolean isHost;
    private boolean inWarRoom;
    private boolean connecting;
    private boolean joining;
    private String myName = "";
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
    private int[] tableOrder = new int[0];

    private long countdownEndAt;
    private long countdownWindowMs;
    private boolean suppressDecisionEvents;
    private final ArrayDeque<SentDecision> sentQueue = new ArrayDeque<>();
    private final ArrayDeque<Long> decisionSendTimes = new ArrayDeque<>();
    private long lastChatSentAt;

    public WarRoomApp() {
        Arrays.fill(cash, (float) GameConfig.INITIAL_CASH);
        Arrays.fill(prices, (float) GameConfig.INITIAL_PRICE);
        Arrays.fill(playerNames, "");
        debounceTimer.setRepeats(false);
        retryTimer.setRepeats(false);
        transientTimer.setRepeats(false);

        root.setBackground(BG);
        root.add(buildLobby(), CARD_LOBBY);
        root.add(buildWarRoom(), CARD_WAR);
        cards.show(root, CARD_LOBBY);

        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setContentPane(root);
        frame.setSize(1440, 900);
        frame.setMinimumSize(new Dimension(1100, 700));
        frame.setLocationRelativeTo(null);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                client.close();
            }
        });
        refreshLobbyCards();
        refreshDecisionLabels();
        refreshCostLabel();
    }

    public void show() {
        frame.setVisible(true);
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            installDarkDefaults();
            new WarRoomApp().show();
        });
    }

    private static void installDarkDefaults() {
        UIManager.put("Panel.background", BG);
        UIManager.put("Label.foreground", FG);
        UIManager.put("Button.background", PANEL);
        UIManager.put("Button.foreground", FG);
        UIManager.put("ToggleButton.background", PANEL);
        UIManager.put("ToggleButton.foreground", FG);
        UIManager.put("CheckBox.background", BG);
        UIManager.put("CheckBox.foreground", FG);
        UIManager.put("RadioButton.background", BG);
        UIManager.put("RadioButton.foreground", FG);
        UIManager.put("TextField.background", PANEL_DARK);
        UIManager.put("TextField.foreground", FG);
        UIManager.put("TextField.caretForeground", FG);
        UIManager.put("TextArea.background", PANEL_DARK);
        UIManager.put("TextArea.foreground", FG);
        UIManager.put("TextArea.caretForeground", FG);
        UIManager.put("Table.background", PANEL_DARK);
        UIManager.put("Table.foreground", FG);
        UIManager.put("Table.gridColor", BORDER);
        UIManager.put("TableHeader.background", PANEL);
        UIManager.put("TableHeader.foreground", FG);
        UIManager.put("ScrollPane.background", BG);
        UIManager.put("Viewport.background", PANEL_DARK);
        UIManager.put("Slider.background", BG);
        UIManager.put("ProgressBar.background", PANEL_DARK);
        UIManager.put("ProgressBar.foreground", ACCENT);
        UIManager.put("OptionPane.background", PANEL);
        UIManager.put("OptionPane.messageForeground", FG);
    }

    // =====================================================================
    // 大廳
    // =====================================================================

    private JPanel buildLobby() {
        JPanel lobby = new JPanel(new BorderLayout(0, 10));
        lobby.setBackground(BG);
        lobby.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        JPanel north = new JPanel(new BorderLayout(0, 8));
        north.setBackground(BG);
        JLabel title = new JLabel("造星操盤手  Idol Market Maker");
        title.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 24));
        title.setForeground(FG);
        JLabel subtitle = new JLabel("11 大娛樂勢力 · 12 回合資本戰 · 選擇一家公司開始操盤");
        subtitle.setForeground(MUTED);
        JPanel titleBox = new JPanel();
        titleBox.setBackground(BG);
        titleBox.setLayout(new BoxLayout(titleBox, BoxLayout.Y_AXIS));
        titleBox.add(title);
        titleBox.add(subtitle);
        north.add(titleBox, BorderLayout.NORTH);

        JPanel inputs = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        inputs.setBackground(BG);
        inputs.add(fieldLabel("伺服器 IP"));
        styleField(hostField);
        inputs.add(hostField);
        inputs.add(fieldLabel("Port"));
        styleField(portField);
        inputs.add(portField);
        inputs.add(fieldLabel("社長暱稱"));
        styleField(nameField);
        inputs.add(nameField);
        styleButton(connectButton);
        connectButton.setToolTipText("僅連線查看席次狀態，不加入遊戲");
        connectButton.addActionListener(e -> connectThen(null));
        inputs.add(connectButton);
        north.add(inputs, BorderLayout.SOUTH);
        lobby.add(north, BorderLayout.NORTH);

        JPanel grid = new JPanel(new GridLayout(3, 4, 10, 10));
        grid.setBackground(BG);
        for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
            grid.add(buildCompanyCard(i));
        }
        grid.add(buildRandomCard());
        lobby.add(grid, BorderLayout.CENTER);

        JPanel south = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        south.setBackground(BG);
        statusLight.setForeground(BAD);
        statusLight.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
        statusLabel.setForeground(MUTED);
        south.add(statusLight);
        south.add(statusLabel);
        lobby.add(south, BorderLayout.SOUTH);
        return lobby;
    }

    private JPanel buildCompanyCard(int companyId) {
        JPanel card = new JPanel();
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBackground(PANEL);
        card.setBorder(cardBorder(BORDER));
        card.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

        JLabel name = new JLabel(GameConfig.COMPANY_NAMES[companyId]);
        name.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
        name.setForeground(ChartPanel.colorFor(companyId));
        JLabel style = new JLabel(COMPANY_STYLES[companyId]);
        style.setForeground(MUTED);
        style.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        JLabel passive = new JLabel("<html><body style='width:190px'>"
                + passiveText(companyId) + "</body></html>");
        passive.setForeground(FG);
        passive.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        JLabel seat = new JLabel("○ 空位可選");
        seat.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        seat.setForeground(GOOD);
        cardSeatLabels[companyId] = seat;

        card.add(Box.createVerticalGlue());
        card.add(name);
        card.add(style);
        card.add(passive);
        card.add(seat);
        card.add(Box.createVerticalGlue());
        card.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                onCardClicked(companyId);
            }

            @Override
            public void mouseEntered(MouseEvent e) {
                card.setBorder(cardBorder(ACCENT));
            }

            @Override
            public void mouseExited(MouseEvent e) {
                card.setBorder(cardBorder(BORDER));
            }
        });
        companyCards[companyId] = card;
        return card;
    }

    private JPanel buildRandomCard() {
        JPanel card = new JPanel();
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBackground(PANEL);
        card.setBorder(cardBorder(BORDER));
        card.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        JLabel name = new JLabel("隨機分配空位");
        name.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
        name.setForeground(ACCENT);
        JLabel hint = new JLabel("<html><body style='width:190px'>"
                + "由伺服器隨機指派一個空位或 AI 託管席次，適合快速開局。</body></html>");
        hint.setForeground(FG);
        hint.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        JLabel seat = new JLabel("▷ 快速加入");
        seat.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        seat.setForeground(ACCENT);
        card.add(Box.createVerticalGlue());
        card.add(name);
        card.add(hint);
        card.add(seat);
        card.add(Box.createVerticalGlue());
        card.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                onCardClicked(-1);
            }

            @Override
            public void mouseEntered(MouseEvent e) {
                card.setBorder(cardBorder(ACCENT));
            }

            @Override
            public void mouseExited(MouseEvent e) {
                card.setBorder(cardBorder(BORDER));
            }
        });
        return card;
    }

    private static Border cardBorder(Color color) {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(color, 1),
                BorderFactory.createEmptyBorder(10, 12, 10, 12));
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
        case 10 -> parts.add(String.format("路人粉額外效用 +%.2f", GameConfig.extraUtility(10, 1)));
        default -> {
            }
        }
        return parts.isEmpty() ? "無專屬加成" : String.join(" · ", parts);
    }

    private void refreshLobbyCards() {
        for (int i = 0; i < GameConfig.NUM_COMPANIES; i++) {
            JLabel seat = cardSeatLabels[i];
            JPanel card = companyCards[i];
            if (seat == null || card == null) {
                continue;
            }
            switch (seatType[i]) {
            case 1 -> {
                    String who = playerNames[i] == null || playerNames[i].isEmpty()
                            ? "真人" : playerNames[i];
                    seat.setText("● 真人操盤中：" + who);
                    seat.setForeground(BAD);
                    card.setBackground(PANEL_DARK);
                }
            case 2 -> {
                    seat.setText("◐ AI 託管中，可搶位");
                    seat.setForeground(WARN);
                    card.setBackground(PANEL);
                }
            default -> {
                    seat.setText("○ 空位可選");
                    seat.setForeground(GOOD);
                    card.setBackground(PANEL);
                }
            }
        }
    }

    private void setStatus(String text, Color color) {
        statusLabel.setText(text);
        statusLabel.setForeground(color);
        statusLight.setForeground(color);
    }

    // =====================================================================
    // 戰情室
    // =====================================================================

    private JPanel buildWarRoom() {
        JPanel war = new JPanel(new BorderLayout(8, 8));
        war.setBackground(BG);
        war.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        war.add(buildWarNorth(), BorderLayout.NORTH);
        war.add(buildWarCenter(), BorderLayout.CENTER);
        war.add(buildWarEast(), BorderLayout.EAST);
        war.add(buildWarWest(), BorderLayout.WEST);
        war.add(buildWarSouth(), BorderLayout.SOUTH);
        return war;
    }

    private JPanel buildWarNorth() {
        JPanel north = new JPanel(new BorderLayout(0, 4));
        north.setBackground(BG);

        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 2));
        row.setBackground(BG);
        roundLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 18));
        roundLabel.setForeground(FG);
        row.add(roundLabel);

        countdownBar.setPreferredSize(new Dimension(190, 16));
        countdownBar.setValue(0);
        countdownBar.setBackground(PANEL_DARK);
        countdownBar.setForeground(ACCENT);
        countdownBar.setBorder(BorderFactory.createLineBorder(BORDER));
        row.add(countdownBar);
        countdownLabel.setForeground(MUTED);
        countdownLabel.setPreferredSize(new Dimension(150, 20));
        row.add(countdownLabel);

        styleButton(modeButton);
        modeButton.addActionListener(e -> onModeButtonClicked());
        row.add(modeButton);
        modeLabel.setForeground(MUTED);
        row.add(modeLabel);

        computeLabel.setForeground(MUTED);
        row.add(computeLabel);
        fanLabel.setForeground(MUTED);
        row.add(fanLabel);
        north.add(row, BorderLayout.NORTH);
        north.add(marquee, BorderLayout.SOUTH);
        updateModeControl();
        return north;
    }

    private JPanel buildWarCenter() {
        JPanel center = new JPanel(new BorderLayout(0, 4));
        center.setBackground(BG);
        JPanel bar = new JPanel(new BorderLayout());
        bar.setBackground(BG);
        ownCompanyLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
        bar.add(ownCompanyLabel, BorderLayout.WEST);
        top5Check.setBackground(BG);
        top5Check.setForeground(FG);
        top5Check.addActionListener(e -> refreshChart());
        bar.add(top5Check, BorderLayout.EAST);
        center.add(bar, BorderLayout.NORTH);
        chart.setBorder(BorderFactory.createLineBorder(BORDER));
        center.add(chart, BorderLayout.CENTER);
        return center;
    }

    private JPanel buildWarEast() {
        JPanel east = new JPanel(new BorderLayout());
        east.setBackground(BG);
        east.setPreferredSize(new Dimension(470, 0));
        east.setBorder(titled("財報排行榜（依股價排序）"));

        table.setBackground(PANEL_DARK);
        table.setForeground(FG);
        table.setGridColor(BORDER);
        table.getTableHeader().setBackground(PANEL);
        table.getTableHeader().setForeground(FG);
        table.setRowHeight(24);
        table.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        table.setShowGrid(true);
        table.getTableHeader().setReorderingAllowed(false);
        table.setDefaultRenderer(Object.class, new LeaderboardRenderer());
        int[] widths = {40, 142, 92, 66, 72, 70};
        for (int i = 0; i < widths.length; i++) {
            table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        JScrollPane scroll = new JScrollPane(table);
        scroll.getViewport().setBackground(PANEL_DARK);
        scroll.setBorder(BorderFactory.createLineBorder(BORDER));
        east.add(scroll, BorderLayout.CENTER);
        return east;
    }

    /** 排行榜渲染：漲跌紅綠（台股慣例）、自身公司列高亮。 */
    private final class LeaderboardRenderer extends DefaultTableCellRenderer {
        private static final long serialVersionUID = 1L;
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value,
                boolean selected, boolean focus,
                int row, int column) {
            Component c = super.getTableCellRendererComponent(
                    t, value, selected, focus, row, column);
            boolean ownRow = row >= 0 && row < tableOrder.length
                    && tableOrder[row] == assignedId;
            c.setBackground(ownRow ? new Color(0x2A, 0x2F, 0x3A) : PANEL_DARK);
            c.setForeground(FG);
            setFont(new Font(Font.SANS_SERIF,
                    ownRow ? Font.BOLD : Font.PLAIN, 13));
            setHorizontalAlignment(column == 1 || column == 2
                    ? SwingConstants.LEFT : SwingConstants.CENTER);
            if (column == 4 && value != null) {
                String text = value.toString();
                if (text.startsWith("+")) {
                    c.setForeground(UP);
                } else if (text.startsWith("-")) {
                    c.setForeground(DOWN);
                } else {
                    c.setForeground(MUTED);
                }
            }
            return c;
        }
    }

    private JPanel buildWarWest() {
        JPanel west = new JPanel(new BorderLayout(0, 6));
        west.setBackground(BG);
        west.setPreferredSize(new Dimension(270, 0));
        west.setBorder(titled("社長聊天室"));

        chatArea.setBackground(PANEL_DARK);
        chatArea.setForeground(FG);
        chatArea.setCaretColor(FG);
        chatArea.setEditable(false);
        chatArea.setLineWrap(true);
        chatArea.setWrapStyleWord(true);
        chatArea.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        JScrollPane scroll = new JScrollPane(chatArea);
        scroll.getViewport().setBackground(PANEL_DARK);
        scroll.setBorder(BorderFactory.createLineBorder(BORDER));
        west.add(scroll, BorderLayout.CENTER);

        JPanel inputRow = new JPanel(new BorderLayout(6, 0));
        inputRow.setBackground(BG);
        styleField(chatField);
        chatField.addActionListener(e -> sendChatFromInput());
        inputRow.add(chatField, BorderLayout.CENTER);
        JButton send = new JButton("送出");
        styleButton(send);
        send.addActionListener(e -> sendChatFromInput());
        inputRow.add(send, BorderLayout.EAST);
        west.add(inputRow, BorderLayout.SOUTH);
        return west;
    }

    private JPanel buildWarSouth() {
        JPanel south = new JPanel(new GridBagLayout());
        south.setBackground(BG);
        south.setBorder(titled("回歸策略操作台（變更後 200ms 自動送出）"));

        budgetSlider.setBackground(BG);
        budgetSlider.addChangeListener(e -> onDecisionUiChanged());
        qualitySlider.setBackground(BG);
        qualitySlider.addChangeListener(e -> onDecisionUiChanged());
        budgetValueLabel.setForeground(FG);
        budgetValueLabel.setPreferredSize(new Dimension(80, 20));
        qualityValueLabel.setForeground(FG);
        qualityValueLabel.setPreferredSize(new Dimension(80, 20));

        JPanel strategies = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        strategies.setBackground(BG);
        ButtonGroup group = new ButtonGroup();
        for (int i = 0; i < strategyButtons.length; i++) {
            JRadioButton rb = new JRadioButton(String.format("%s（品質費 %.2fx）",
                    GameConfig.STRATEGY_NAMES[i], GameConfig.STRAT_COST_MULT[i]));
            rb.setBackground(BG);
            rb.setForeground(FG);
            rb.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
            rb.addActionListener(e -> onDecisionUiChanged());
            strategyButtons[i] = rb;
            group.add(rb);
            strategies.add(rb);
        }
        strategyButtons[0].setSelected(true);

        ecoCheck.setBackground(BG);
        ecoCheck.setForeground(WARN);
        ecoCheck.addActionListener(e -> {
            updateDecisionControlsEnabled();
            onDecisionUiChanged();
        });

        costLabel.setForeground(FG);
        ackLabel.setForeground(MUTED);
        ackLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        transientLabel.setForeground(WARN);
        transientLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        styleButton(submitButton);
        submitButton.setBackground(new Color(0x1D, 0x4E, 0x63));
        submitButton.addActionListener(e -> {
            debounceTimer.stop();
            submitDecision();
        });

        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(3, 6, 3, 6);
        gc.anchor = GridBagConstraints.WEST;

        gc.gridx = 0;
        gc.gridy = 0;
        south.add(fieldLabel("宣傳預算"), gc);
        gc.gridx = 1;
        gc.weightx = 1.0;
        gc.fill = GridBagConstraints.HORIZONTAL;
        south.add(budgetSlider, gc);
        gc.gridx = 2;
        gc.weightx = 0;
        gc.fill = GridBagConstraints.NONE;
        south.add(budgetValueLabel, gc);

        gc.gridx = 0;
        gc.gridy = 1;
        south.add(fieldLabel("製作水準"), gc);
        gc.gridx = 1;
        gc.weightx = 1.0;
        gc.fill = GridBagConstraints.HORIZONTAL;
        south.add(qualitySlider, gc);
        gc.gridx = 2;
        gc.weightx = 0;
        gc.fill = GridBagConstraints.NONE;
        south.add(qualityValueLabel, gc);

        gc.gridx = 0;
        gc.gridy = 2;
        south.add(fieldLabel("回歸策略"), gc);
        gc.gridx = 1;
        south.add(strategies, gc);
        gc.gridx = 2;
        south.add(ecoCheck, gc);

        gc.gridx = 0;
        gc.gridy = 3;
        gc.gridwidth = 2;
        JPanel statusRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 14, 0));
        statusRow.setBackground(BG);
        statusRow.add(costLabel);
        statusRow.add(ackLabel);
        statusRow.add(transientLabel);
        south.add(statusRow, gc);
        gc.gridx = 2;
        gc.gridwidth = 1;
        gc.anchor = GridBagConstraints.EAST;
        south.add(submitButton, gc);
        return south;
    }

    /** 新聞跑馬燈：Timer 捲動 headline（規格 §6 北區）。 */
    private static final class MarqueePanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private String text = "等待市場快訊…";
        private int offset;
        private int textWidth;

        MarqueePanel() {
            setBackground(PANEL_DARK);
            setBorder(BorderFactory.createLineBorder(BORDER));
            setPreferredSize(new Dimension(0, 28));
            Timer timer = new Timer(30, e -> {
                offset -= 2;
                if (offset < -textWidth) {
                    offset = getWidth();
                }
                repaint();
            });
            timer.start();
        }

        void setHeadline(String headline) {
            text = headline;
            offset = getWidth();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            g.setColor(PANEL_DARK);
            g.fillRect(0, 0, getWidth(), getHeight());
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
            textWidth = g.getFontMetrics().stringWidth(text);
            g.setColor(WARN);
            int y = (getHeight() + g.getFontMetrics().getAscent()
                    - g.getFontMetrics().getDescent()) / 2;
            g.drawString(text, offset, y);
        }
    }

    // ---- 元件樣式輔助 ----

    private static JLabel fieldLabel(String text) {
        JLabel label = new JLabel(text);
        label.setForeground(MUTED);
        return label;
    }

    private static void styleField(JTextField field) {
        field.setBackground(PANEL_DARK);
        field.setForeground(FG);
        field.setCaretColor(FG);
        field.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER),
                BorderFactory.createEmptyBorder(4, 6, 4, 6)));
    }

    private static void styleButton(JButton button) {
        button.setBackground(PANEL);
        button.setForeground(FG);
        button.setFocusPainted(false);
        button.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER),
                BorderFactory.createEmptyBorder(5, 12, 5, 12)));
    }

    private static Border titled(String title) {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(BORDER), title,
                javax.swing.border.TitledBorder.LEFT,
                javax.swing.border.TitledBorder.TOP,
                new Font(Font.SANS_SERIF, Font.BOLD, 12), MUTED),
                BorderFactory.createEmptyBorder(4, 6, 6, 6));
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
     * 連線（若尚未連線）後 optionally 送 JOIN。
     * joinCompanyId 為 null 表示僅連線查看席次；-1 表示隨機分配。
     * connect 為阻塞呼叫，放在背景執行緒，結果回 EDT 處理。
     */
    private void connectThen(Integer joinCompanyId) {
        if (connecting || joining) {
            return;
        }
        String host = hostField.getText().trim();
        String name = sanitizeName(nameField.getText());
        int port;
        try {
            port = Integer.parseInt(portField.getText().trim());
        } catch (NumberFormatException e) {
            port = -1;
        }
        if (host.isEmpty() || port < 1 || port > 65535 || name.isEmpty()) {
            JOptionPane.showMessageDialog(frame,
                    "請確認伺服器 IP、Port（1–65535）與社長暱稱皆已正確填寫。",
                    "輸入不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        myName = name;

        if (client.isConnected()) {
            if (joinCompanyId!= null) {
                doJoin(joinCompanyId);
            } else {
                setStatus("已連線，請點選公司卡片加入", GOOD);
            }
            return;
        }

        connecting = true;
        connectButton.setEnabled(false);
        setStatus("連線中：" + host + ":" + port + " …", WARN);
        final String connectHost = host;
        final int connectPort = port;
        Thread thread = new Thread(() -> {
            try {
                client.connect(connectHost, connectPort);
                SwingUtilities.invokeLater(() -> {
                    connecting = false;
                    connectButton.setEnabled(true);
                    if (!client.isConnected()) {
                        joining = false;
                        setStatus("連線已中斷，請重新連線", BAD);
                        return;
                    }
                    setStatus("已連線：" + connectHost + ":" + connectPort, GOOD);
                    if (joinCompanyId!= null) {
                        doJoin(joinCompanyId);
                    } else {
                        setStatus("已連線，請點選公司卡片加入", GOOD);
                    }
                });
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> {
                    connecting = false;
                    joining = false;
                    connectButton.setEnabled(true);
                    setStatus("連線失敗：" + e.getMessage(), BAD);
                    JOptionPane.showMessageDialog(frame,
                            "無法連線至 " + connectHost + ":" + connectPort + "\n" + e.getMessage(),
                            "連線失敗", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "client-connect");
        thread.setDaemon(true);
        thread.start();
    }

    private void doJoin(int companyId) {
        joining = true;
        setStatus(companyId < 0? "隨機分配席次中…": "加入 " + companyName(companyId) + " 中…", WARN);
        client.join(companyId, myName);
    }

    /** 暱稱清理：去控制字元、截斷至 20 字（modified UTF-8 &le; 64B 的安全範圍）。 */
    private static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 20; i++) {
            char c = raw.charAt(i);
            if (c > 0x1F && c!= 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private void backToLobby(String status, Color color) {
        inWarRoom = false;
        assignedId = -1;
        isHost = false;
        joining = false;
        connecting = false;
        connectButton.setEnabled(true);
        countdownTimer.stop();
        debounceTimer.stop();
        retryTimer.stop();
        cards.show(root, CARD_LOBBY);
        setStatus(status, color);
        refreshLobbyCards();
    }

    // =====================================================================
    // 決策送出（debounce + 本地限頻）
    // =====================================================================

    private double currentBudget() {
        return budgetSlider.getValue() / 10.0;
    }

    private double currentQuality() {
        return qualitySlider.getValue() / 10.0;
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
        if (assignedId >= 0 && inWarRoom) {
            debounceTimer.restart();
        }
    }

    /** 立即送出目前決策；受本地限頻擋下時排程重試（值以重試當下 UI 為準）。 */
    private void submitDecision() {
        if (assignedId < 0 ||!inWarRoom) {
            return;
        }
        if (!client.isConnected()) {
            showTransient("尚未連線，決策未送出");
            return;
        }
        if (!acquireDecisionPermit()) {
            retryTimer.restart();
            return;
        }
        boolean eco = ecoCheck.isSelected();
        float budget = eco? 0.0f: (float) currentBudget();
        float quality = eco? 0.0f: (float) currentQuality();
        sentQueue.addLast(new SentDecision(budget, quality, eco));
        while (sentQueue.size() > 32) {
            sentQueue.pollFirst();
        }
        ackLabel.setForeground(MUTED);
        ackLabel.setText("等待伺服器確認…");
        client.sendDecision(assignedId, budget, quality, selectedStrategy(), eco? 1: 0);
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
        boolean enabled =!ecoCheck.isSelected();
        budgetSlider.setEnabled(enabled);
        qualitySlider.setEnabled(enabled);
        for (JRadioButton rb: strategyButtons) {
            rb.setEnabled(enabled);
        }
    }

    private void refreshDecisionLabels() {
        budgetValueLabel.setText(String.format("%.1f M", currentBudget()));
        qualityValueLabel.setText(String.format("%.1f", currentQuality()));
    }

    private void refreshCostLabel() {
        if (ecoCheck.isSelected()) {
            costLabel.setForeground(WARN);
            costLabel.setText(String.format("預估總成本：%.1f M（休團維持費）",
                    GameConfig.ECO_OPEX));
            return;
        }
        int company = assignedId >= 0? assignedId: 0;
        double qualityCost = GameConfig.qualityCost(
                company, currentQuality(), selectedStrategy());
        double total = currentBudget() + qualityCost;
        double myCash = assignedId >= 0? cash[assignedId]: GameConfig.INITIAL_CASH;
        String text = String.format("預估總成本：%.1f M（預算 %.1f + 製作費 %.1f）",
                total, currentBudget(), qualityCost);
        if (myCash < 5.0) {
            costLabel.setForeground(BAD);
            text += "　現金低於 5M，將強制財務重整";
        } else if (total > myCash) {
            costLabel.setForeground(BAD);
            text += String.format("　超過現金 %.1f M，伺服器將裁剪", myCash);
        } else if (total < GameConfig.ECO_OPEX) {
            costLabel.setForeground(WARN);
            text += String.format("　低於成本地板 %.0f M，將以地板計費",
                    GameConfig.ECO_OPEX);
        } else {
            costLabel.setForeground(FG);
        }
        costLabel.setText(text);
    }

    // =====================================================================
    // 戰情室顯示更新
    // =====================================================================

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
            return cmp!= 0? cmp: Integer.compare(a, b);
        });
        tableOrder = Arrays.stream(order).mapToInt(Integer::intValue).toArray();

        float[] prev = priceHistory.size() >= 2
                ? priceHistory.get(priceHistory.size() - 2): null;
        tableModel.setRowCount(0);
        for (int rank = 0; rank < order.length; rank++) {
            int id = order[rank];
            double changePct = 0.0;
            if (prev!= null && id < prev.length && prev[id] > 0) {
                changePct = (prices[id] - prev[id]) / prev[id] * 100.0;
            }
            String change = String.format("%+.2f%%", changePct);
            if (changePct == 0.0) {
                change = "0.00%";
            }
            tableModel.addRow(new Object[]{
                "#" + (rank + 1),
                companyName(id),
                operatorLabel(id),
                String.format("%.2f", prices[id]),
                change,
                String.format("%.1f", cash[id])
            });
        }
    }

    private String operatorLabel(int companyId) {
        if (seatType[companyId] == 1) {
            String name = playerNames[companyId];
            return (name == null || name.isEmpty())? "[玩家]": name;
        }
        return seatType[companyId] == 2? "[AI 託管]": "[AI]";
    }

    private void updateRoundLabel() {
        roundLabel.setText(currentRound <= 0
                ? "等待開局"
                : "Round " + currentRound + " / " + GameConfig.TOTAL_ROUNDS);
    }

    private void startCountdown(long windowMs) {
        countdownWindowMs = Math.max(1, windowMs);
        countdownEndAt = System.currentTimeMillis() + windowMs;
        countdownBar.setForeground(ACCENT);
        countdownTimer.restart();
        tickCountdown();
    }

    private void tickCountdown() {
        long remain = countdownEndAt - System.currentTimeMillis();
        if (remain <= 0) {
            countdownTimer.stop();
            countdownBar.setValue(0);
            countdownLabel.setText("結算中…");
            return;
        }
        countdownBar.setValue((int) (remain * 1000 / countdownWindowMs));
        countdownBar.setForeground(remain < 3000? BAD: ACCENT);
        countdownLabel.setText(String.format("決策倒數 %.1f 秒", remain / 1000.0));
    }

    private void stopCountdown(String label) {
        countdownTimer.stop();
        countdownBar.setValue(0);
        countdownLabel.setText(label);
    }

    private static String modeName(int mode) {
        return mode == 1? "多核": "單核";
    }

    private void updateModeControl() {
        modeButton.setVisible(isHost);
        modeLabel.setVisible(!isHost);
        if (isHost) {
            String text = "算力模式：" + modeName(activeMode);
            if (modeSwitchPending && pendingMode!= activeMode) {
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
        if (!isHost ||!client.isConnected()) {
            return;
        }
        pendingMode = 1 - pendingMode;
        modeSwitchPending = true;
        client.sendModeSwitch(pendingMode);
        updateModeControl();
    }

    private void appendChat(String line) {
        if (chatArea.getDocument().getLength() > 30_000) {
            chatArea.setText(chatArea.getText().substring(15_000));
        }
        chatArea.append(line + "\n");
        chatArea.setCaretPosition(chatArea.getDocument().getLength());
    }

    private void appendSystem(String message) {
        appendChat("【系統】" + message);
    }

    private void showTransient(String message) {
        transientLabel.setText(message);
        transientTimer.restart();
    }

    private void sendChatFromInput() {
        String text = chatField.getText().trim();
        if (text.isEmpty() || assignedId < 0) {
            return;
        }
        if (!client.isConnected()) {
            showTransient("尚未連線，訊息未送出");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastChatSentAt < MIN_CHAT_INTERVAL_MS) {
            showTransient("操作過於頻繁，請稍候再試");
            return;
        }
        if (text.length() > MAX_CHAT_CHARS) {
            text = text.substring(0, MAX_CHAT_CHARS);
        }
        lastChatSentAt = now;
        chatField.setText("");
        // 伺服器廣播回送後才顯示，避免與回送重複。
        client.sendChat(assignedId, text);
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

    // =====================================================================
    // NetworkClient.Listener 回呼（NetworkClient 保證在 EDT 上呼叫）
    // =====================================================================

    @Override
    public void onJoinResult(Protocol.JoinResult result) {
        joining = false;
        if (!result.ok() || result.assignedId() < 0
                || result.assignedId() >= GameConfig.NUM_COMPANIES) {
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
        copyInto(result.cash(), cash);
        Arrays.fill(revenues, 0.0f);
        seatType[assignedId] = 1;
        playerNames[assignedId] = myName;

        priceHistory.clear();
        if (result.priceHistory()!= null) {
            for (float[] row: result.priceHistory()) {
                if (row!= null) {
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

        // 決策台預設值：預算 37M（近似均衡基準）、品質 1.5、均衡策略、非休團。
        suppressDecisionEvents = true;
        try {
            int maxTenths = Math.max(100, (int) Math.ceil(cash[assignedId] * 10));
            budgetSlider.setMaximum(maxTenths);
            budgetSlider.setValue((int) Math.round(
                    Math.min(37.0, cash[assignedId]) * 10));
            qualitySlider.setValue(15);
            strategyButtons[0].setSelected(true);
            ecoCheck.setSelected(false);
        } finally {
            suppressDecisionEvents = false;
        }
        updateDecisionControlsEnabled();
        sentQueue.clear();
        ackLabel.setText("");

        ownCompanyLabel.setText("操盤：" + companyName(assignedId)
                + (isHost? "（房主）": ""));
        ownCompanyLabel.setForeground(ChartPanel.colorFor(assignedId));
        fanLabel.setText(String.format("粉絲規模：%,d", result.fanCount()));
        computeLabel.setText("結算耗時：—");
        updateRoundLabel();
        updateModeControl();
        refreshChart();
        refreshTable();
        refreshDecisionLabels();
        refreshCostLabel();
        refreshLobbyCards();

        inWarRoom = true;
        cards.show(root, CARD_WAR);
        appendSystem("已加入 " + companyName(assignedId)
                + (isHost? "，你是房主，可切換單／多核模式": ""));
        if (result.remainMs() > 0) {
            startCountdown(result.remainMs());
        } else {
            stopCountdown(currentRound <= 0? "等待開局…": "結算中…");
        }
        if (currentRound >= 1) {
            // 中途加入／重連：立即登記目前決策（結算中則由伺服器排入下一回合）。
            submitDecision();
        }
    }

    @Override
    public void onLobbyState(Protocol.LobbyState state) {
        hostId = state.hostCompanyId();
        if (state.seatType()!= null) {
            System.arraycopy(state.seatType(), 0, seatType, 0,
                    Math.min(state.seatType().length, seatType.length));
        }
        if (state.playerNames()!= null) {
            for (int i = 0; i < Math.min(state.playerNames().length, playerNames.length); i++) {
                playerNames[i] = state.playerNames()[i] == null? "": state.playerNames()[i];
            }
        }
        refreshLobbyCards();

        boolean allEmpty = true;
        for (byte seat: seatType) {
            if (seat!= 0) {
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
                    + (isHost? "（房主）": ""));
            updateModeControl();
            refreshTable();
        }
    }

    @Override
    public void onRoundStart(Protocol.RoundStart start) {
        currentRound = start.round();
        // 房主先前切換的模式於本回合生效（§5.2 PKT_MODE_SWITCH）。
        activeMode = pendingMode;
        modeSwitchPending = false;
        updateRoundLabel();
        updateModeControl();
        startCountdown(start.windowMs());
        if (inWarRoom && assignedId >= 0) {
            // 自動送出目前決策，確保未操作滑桿時也有決策登記；
            // 若上回合有 queuedForNext 決策，滑桿值即為該決策，送出結果一致。
            debounceTimer.stop();
            submitDecision();
        }
    }

    @Override
    public void onDecisionAck(Protocol.DecisionAck ack) {
        SentDecision sent = sentQueue.pollFirst();
        String queued = ack.queuedForNext()? "（下一回合生效）": "";
        boolean clipped = sent!= null &&!sent.eco()
                && (Math.abs(ack.clampedBudget() - sent.budget()) > 0.01f
                || Math.abs(ack.clampedQuality() - sent.quality()) > 0.001f);
        if (clipped) {
            ackLabel.setForeground(WARN);
            ackLabel.setText(String.format(
                    "伺服器已裁剪：預算 %.1f M／品質 %.2f%s",
                    ack.clampedBudget(), ack.clampedQuality(), queued));
        } else {
            ackLabel.setForeground(MUTED);
            ackLabel.setText("決策已接受（Round " + ack.acceptedRound() + "）" + queued);
        }
    }

    @Override
    public void onMarketTick(Protocol.MarketTick tick) {
        currentRound = tick.round();
        activeMode = tick.activeMode();
        if (!modeSwitchPending) {
            pendingMode = activeMode;
        }
        copyInto(tick.cash(), cash);
        copyInto(tick.prices(), prices);
        copyInto(tick.revenues(), revenues);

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
                int maxTenths = Math.max(0, (int) Math.ceil(cash[assignedId] * 10));
                if (budgetSlider.getMaximum()!= maxTenths) {
                    budgetSlider.setMaximum(Math.max(1, maxTenths));
                }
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
        refreshChart();
        refreshTable();
        refreshDecisionLabels();
        refreshCostLabel();
    }

    @Override
    public void onNewsEvent(Protocol.NewsEvent news) {
        String headline = news.headline() == null? "": news.headline();
        marquee.setHeadline("【快訊】" + headline);
        appendChat("【快訊】" + headline);
    }

    @Override
    public void onChat(Protocol.Chat chat) {
        String message = chat.message() == null? "": chat.message();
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
                    + (isHost? "（房主）": ""));
        }
        if (isHost &&!wasHost) {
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
                ? "": "（" + error.reason() + "）";
        switch (error.errorCode()) {
        case Protocol.ERR_SEAT_TAKEN -> {
                joining = false;
                setStatus("該席次已被真人玩家佔用，請選擇其他公司" + reason, WARN);
                JOptionPane.showMessageDialog(frame,
                        "該席次已被真人玩家佔用，請選擇空位或 AI 託管席次。" + reason,
                        "席次已被佔用", JOptionPane.WARNING_MESSAGE);
            }
        case Protocol.ERR_VERSION_MISMATCH -> {
                JOptionPane.showMessageDialog(frame,
                        "協定版本不符，請更新客戶端後再連線。" + reason,
                        "版本不符", JOptionPane.ERROR_MESSAGE);
                client.close();
                backToLobby("協定版本不符，連線已關閉", BAD);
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
                JOptionPane.showMessageDialog(frame,
                        "伺服器已關閉。" + reason,
                        "伺服器關閉", JOptionPane.INFORMATION_MESSAGE);
                client.close();
                backToLobby("伺服器已關閉", BAD);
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
                    setStatus("參數錯誤" + reason, WARN);
                }
            }
        default -> {
                if (inWarRoom) {
                    showTransient("伺服器錯誤（code " + error.errorCode() + "）" + reason);
                } else {
                    joining = false;
                    setStatus("伺服器錯誤（code " + error.errorCode() + "）" + reason, WARN);
                }
            }
        }
    }

    @Override
    public void onGameOver(Protocol.GameOver gameOver) {
        stopCountdown("賽季結束");
        StringBuilder sb = new StringBuilder();
        sb.append("【賽季結束 — 最終排名】\n");
        int[] ranked = gameOver.rankedCompanyIds();
        if (ranked!= null) {
            for (int rank = 0; rank < ranked.length; rank++) {
                int id = ranked[rank];
                float finalPrice = valueAt(gameOver.finalPrices(), id);
                float cumRev = valueAt(gameOver.cumulativeRevenues(), id);
                sb.append(String.format("#%-2d %-22s 股價 %8.2f　累計營收 %8.1f M　[%s]%s%n",
                        rank + 1, companyName(id), finalPrice, cumRev,
                        operatorLabel(id), id == assignedId? "　★ 你": ""));
            }
        }
        sb.append("約 30 秒後自動開新賽季，將切回大廳重新選擇公司。");
        String text = sb.toString();
        for (String line: text.split("\n")) {
            appendChat(line);
        }
        JTextArea area = new JTextArea(text, 14, 66);
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        area.setBackground(PANEL_DARK);
        area.setForeground(FG);
        JScrollPane scroll = new JScrollPane(area);
        scroll.getViewport().setBackground(PANEL_DARK);
        scroll.setPreferredSize(new Dimension(600, 320));
        JOptionPane.showMessageDialog(frame, scroll,
                "賽季結束 — 最終排名", JOptionPane.INFORMATION_MESSAGE);
    }

    @Override
    public void onDisconnected(String reason) {
        Arrays.fill(seatType, (byte) 0);
        Arrays.fill(playerNames, "");
        hostId = -1;
        backToLobby("已斷線：" + reason + "（點選公司卡片可重新連線）", BAD);
    }

    private static float valueAt(float[] values, int index) {
        if (values == null || index < 0 || index >= values.length) {
            return 0.0f;
        }
        return values[index];
    }
}
