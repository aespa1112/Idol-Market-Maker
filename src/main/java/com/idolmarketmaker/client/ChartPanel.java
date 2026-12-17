package com.idolmarketmaker.client;

import com.idolmarketmaker.common.GameConfig;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.swing.JPanel;

/**
 * 11 社股價走勢圖（規格 §6 中區）：Graphics2D 焦點凸顯繪圖法。
 *
 * <ul>
 *   <li>深色背景 {@code #181A20}，抗鋸齒、格線、回合／股價軸標籤。</li>
 *   <li>玩家自身公司（focus）以 3.5px 粗線繪製並標示即時股價標籤，
 *       其餘公司以半透明細線呈現。</li>
 *   <li>{@code top5Only} 時僅繪製最新股價前 5 名，focus 若不在前 5 名
 *       仍強制繪製（至多 6 條線）。</li>
 *   <li>X 軸固定為 Round 0..{@link GameConfig#TOTAL_ROUNDS}，
 *       {@code priceHistory.get(k)} 為 Round k 結算後股價（[0] 為初始股價），
 *       線條隨回合推進由左向右生長。</li>
 * </ul>
 *
 * <p>所有方法皆應在 Swing EDT 上呼叫（setData 內含 repaint）。</p>
 */
public final class ChartPanel extends JPanel {

    private static final long serialVersionUID = 1L;

    public static final Color BACKGROUND = new Color(0x18, 0x1A, 0x20);

    private static final Color GRID = new Color(0x2C, 0x30, 0x3A);
    private static final Color AXIS_TEXT = new Color(0x9A, 0xA0, 0xAE);
    private static final Color EMPTY_TEXT = new Color(0x6B, 0x72, 0x80);

    /** 11 社固定配色（深色底上可辨識），索引即 companyId。 */
    private static final Color[] COMPANY_COLORS = {
            new Color(0x4F, 0xC3, 0xF7), // 0 HYBE-X
            new Color(0xFF, 0x8A, 0x65), // 1 SM-Lab
            new Color(0xAE, 0xD5, 0x81), // 2 JYP-Star
            new Color(0xFF, 0xD5, 0x4F), // 3 YG-Black
            new Color(0xBA, 0x68, 0xC8), // 4 Kakao-Melon
            new Color(0x4D, 0xB6, 0xAC), // 5 CJ-Mnet
            new Color(0xF0, 0x62, 0x92), // 6 CUBE-CubeX
            new Color(0x90, 0xA4, 0xAE), // 7 FNC-BandLive
            new Color(0xDC, 0xE7, 0x75), // 8 Blitzway
            new Color(0x79, 0x86, 0xCB), // 9 RBW-VocalHaus
            new Color(0xFF, 0xB7, 0x4D)  // 10 Fantagio
    };

    private static final int MARGIN_LEFT = 58;
    private static final int MARGIN_RIGHT = 26;
    private static final int MARGIN_TOP = 20;
    private static final int MARGIN_BOTTOM = 36;
    private static final int GRID_ROWS = 5;

    private List<float[]> priceHistory = List.of();
    private int focusCompanyId = -1;
    private boolean top5Only;

    public ChartPanel() {
        setBackground(BACKGROUND);
        setPreferredSize(new Dimension(680, 440));
        setMinimumSize(new Dimension(320, 240));
    }

    /** 公司固定配色，供排行榜／大廳卡片共用同一色票。 */
    public static Color colorFor(int companyId) {
        if (companyId < 0 || companyId >= COMPANY_COLORS.length) {
            return AXIS_TEXT;
        }
        return COMPANY_COLORS[companyId];
    }

    /**
     * 設定走勢資料並重繪。priceHistory 的每一列為某一回合的 11 社股價
     * （索引即回合數）；傳入資料會被深拷貝，呼叫端後續修改不影響圖表。
     */
    public void setData(List<float[]> priceHistory, int focusCompanyId, boolean top5Only) {
        List<float[]> copy = new ArrayList<>();
        if (priceHistory != null) {
            for (float[] row : priceHistory) {
                copy.add(row == null ? null : row.clone());
            }
        }
        this.priceHistory = copy;
        this.focusCompanyId = focusCompanyId;
        this.top5Only = top5Only;
        repaint();
    }

    /** {@link #setData(List, int, boolean)} 的陣列版本（對應 JOIN_RESULT 的 float[][]）。 */
    public void setData(float[][] priceHistory, int focusCompanyId, boolean top5Only) {
        setData(priceHistory == null ? null : Arrays.asList(priceHistory),
                focusCompanyId, top5Only);
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            paintChart(g2);
        } finally {
            g2.dispose();
        }
    }

    private void paintChart(Graphics2D g2) {
        int width = getWidth();
        int height = getHeight();
        g2.setColor(BACKGROUND);
        g2.fillRect(0, 0, width, height);

        List<Integer> visible = visibleCompanies();
        if (visible.isEmpty() || !hasAnyPoint(visible)) {
            g2.setColor(EMPTY_TEXT);
            g2.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 15));
            String text = "尚無股價資料，等待回合結算…";
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, (width - fm.stringWidth(text)) / 2, height / 2);
            return;
        }

        int plotX = MARGIN_LEFT;
        int plotY = MARGIN_TOP;
        int plotW = Math.max(10, width - MARGIN_LEFT - MARGIN_RIGHT);
        int plotH = Math.max(10, height - MARGIN_TOP - MARGIN_BOTTOM);
        int maxRound = Math.max(GameConfig.TOTAL_ROUNDS, priceHistory.size() - 1);

        double[] range = priceRange(visible);
        double minPrice = range[0];
        double maxPrice = range[1];

        drawGridAndAxes(g2, plotX, plotY, plotW, plotH, maxRound, minPrice, maxPrice);

        // 先畫非 focus（半透明細線），最後畫 focus（粗線 + 標籤），確保焦點在最上層。
        for (int companyId : visible) {
            if (companyId != focusCompanyId) {
                drawSeries(g2, companyId, false, plotX, plotY, plotW, plotH,
                        maxRound, minPrice, maxPrice);
            }
        }
        if (focusCompanyId >= 0 && visible.contains(focusCompanyId)) {
            drawSeries(g2, focusCompanyId, true, plotX, plotY, plotW, plotH,
                    maxRound, minPrice, maxPrice);
        }
    }

    /** 要繪製的公司清單：全部 11 家，或最新股價前 5 名 + focus。 */
    private List<Integer> visibleCompanies() {
        int n = GameConfig.NUM_COMPANIES;
        List<Integer> all = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            all.add(i);
        }
        if (!top5Only || priceHistory.isEmpty()) {
            return all;
        }
        float[] latest = priceHistory.get(priceHistory.size() - 1);
        if (latest == null) {
            return all;
        }
        List<Integer> ranked = new ArrayList<>(all);
        ranked.sort((a, b) -> {
            int cmp = Float.compare(priceAt(latest, b), priceAt(latest, a));
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        List<Integer> top = new ArrayList<>(ranked.subList(0, Math.min(5, ranked.size())));
        if (focusCompanyId >= 0 && focusCompanyId < n && !top.contains(focusCompanyId)) {
            top.add(focusCompanyId);
        }
        return top;
    }

    private boolean hasAnyPoint(List<Integer> visible) {
        for (float[] row : priceHistory) {
            if (row == null) {
                continue;
            }
            for (int companyId : visible) {
                if (Float.isFinite(priceAt(row, companyId))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 可見線條的股價範圍（含上下 padding；全等值時展開 ±5）。 */
    private double[] priceRange(List<Integer> visible) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (float[] row : priceHistory) {
            if (row == null) {
                continue;
            }
            for (int companyId : visible) {
                float v = priceAt(row, companyId);
                if (Float.isFinite(v)) {
                    min = Math.min(min, v);
                    max = Math.max(max, v);
                }
            }
        }
        if (!Double.isFinite(min) || !Double.isFinite(max)) {
            return new double[]{0.0, 1.0};
        }
        if (max - min < 1.0) {
            double mid = (min + max) / 2.0;
            return new double[]{mid - 5.0, mid + 5.0};
        }
        double pad = (max - min) * 0.08;
        return new double[]{min - pad, max + pad};
    }

    private void drawGridAndAxes(Graphics2D g2, int plotX, int plotY, int plotW, int plotH,
                                 int maxRound, double minPrice, double maxPrice) {
        g2.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        FontMetrics fm = g2.getFontMetrics();

        // 水平格線 + 股價刻度
        for (int i = 0; i <= GRID_ROWS; i++) {
            int y = plotY + (int) Math.round(plotH * (double) i / GRID_ROWS);
            g2.setColor(GRID);
            g2.setStroke(new BasicStroke(1.0f));
            g2.drawLine(plotX, y, plotX + plotW, y);
            double price = maxPrice - (maxPrice - minPrice) * i / GRID_ROWS;
            String label = String.format("%.0f", price);
            g2.setColor(AXIS_TEXT);
            g2.drawString(label, plotX - fm.stringWidth(label) - 8,
                    y + fm.getAscent() / 2 - 1);
        }

        // 垂直格線 + 回合刻度（R0..R12）
        for (int round = 0; round <= maxRound; round++) {
            int x = xForRound(round, plotX, plotW, maxRound);
            g2.setColor(GRID);
            g2.drawLine(x, plotY, x, plotY + plotH);
            String label = "R" + round;
            g2.setColor(AXIS_TEXT);
            g2.drawString(label, x - fm.stringWidth(label) / 2,
                    plotY + plotH + fm.getAscent() + 6);
        }

        // 軸標題
        g2.setColor(AXIS_TEXT);
        g2.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
        g2.drawString("股價", 6, plotY - 6);
        String xTitle = "回合";
        g2.drawString(xTitle, plotX + plotW - fm.stringWidth(xTitle),
                plotY + plotH + fm.getAscent() + 22);
    }

    private void drawSeries(Graphics2D g2, int companyId, boolean focus,
                            int plotX, int plotY, int plotW, int plotH,
                            int maxRound, double minPrice, double maxPrice) {
        Color base = colorFor(companyId);
        Color color = focus ? base
                : new Color(base.getRed(), base.getGreen(), base.getBlue(), 110);
        g2.setColor(color);
        g2.setStroke(new BasicStroke(focus ? 3.5f : 1.2f,
                BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));

        int prevX = 0;
        int prevY = 0;
        boolean hasPrev = false;
        int lastX = 0;
        int lastY = 0;
        float lastPrice = Float.NaN;

        for (int round = 0; round < priceHistory.size(); round++) {
            float price = priceAt(priceHistory.get(round), companyId);
            if (!Float.isFinite(price)) {
                hasPrev = false;
                continue;
            }
            int x = xForRound(round, plotX, plotW, maxRound);
            int y = yForPrice(price, plotY, plotH, minPrice, maxPrice);
            if (hasPrev) {
                g2.drawLine(prevX, prevY, x, y);
            }
            prevX = x;
            prevY = y;
            hasPrev = true;
            lastX = x;
            lastY = y;
            lastPrice = price;
        }

        if (!Float.isFinite(lastPrice)) {
            return;
        }
        // 最新點圓點；focus 額外標示公司名 + 即時股價。
        int r = focus ? 4 : 2;
        g2.fillOval(lastX - r, lastY - r, r * 2, r * 2);
        if (focus) {
            String name = companyId < GameConfig.COMPANY_NAMES.length
                    ? GameConfig.COMPANY_NAMES[companyId] : ("#" + companyId);
            String label = String.format("%s  %.1f", name, lastPrice);
            g2.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
            FontMetrics fm = g2.getFontMetrics();
            int textW = fm.stringWidth(label);
            int labelX = lastX + 10;
            if (labelX + textW > getWidth() - 4) {
                labelX = Math.max(4, lastX - textW - 10);
            }
            int labelY = Math.max(fm.getAscent() + 2,
                    Math.min(getHeight() - 4, lastY + fm.getAscent() / 2 - 1));
            // 深色描邊底，提升標籤在線條上的可讀性。
            g2.setColor(new Color(0x18, 0x1A, 0x20, 200));
            g2.fillRoundRect(labelX - 4, labelY - fm.getAscent() - 2,
                    textW + 8, fm.getHeight() + 4, 6, 6);
            g2.setColor(base);
            g2.drawString(label, labelX, labelY);
        }
    }

    private static int xForRound(int round, int plotX, int plotW, int maxRound) {
        return plotX + (int) Math.round(plotW * (double) round / Math.max(1, maxRound));
    }

    private static int yForPrice(double price, int plotY, int plotH,
                                 double minPrice, double maxPrice) {
        double ratio = (price - minPrice) / (maxPrice - minPrice);
        return plotY + (int) Math.round(plotH * (1.0 - ratio));
    }

    private static float priceAt(float[] row, int companyId) {
        if (row == null || companyId < 0 || companyId >= row.length) {
            return Float.NaN;
        }
        return row[companyId];
    }
}
