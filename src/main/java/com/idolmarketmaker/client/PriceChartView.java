package com.idolmarketmaker.client;

import com.idolmarketmaker.common.GameConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;

/**
 * 11 社股價走勢圖（規格 §6 中區）：JavaFX Canvas 焦點凸顯繪圖法。
 *
 * <ul>
 *   <li>深色背景 {@code #181A20}，格線、回合／股價軸標籤。</li>
 *   <li>玩家自身公司（focus）以 3.5px 粗線繪製並標示即時股價標籤，
 *       其餘公司以半透明細線呈現。</li>
 *   <li>{@code top5Only} 時僅繪製最新股價前 5 名，focus 若不在前 5 名
 *       仍強制繪製（至多 6 條線）。</li>
 *   <li>X 軸固定為 Round 0..{@link GameConfig#TOTAL_ROUNDS}，
 *       {@code priceHistory.get(k)} 為 Round k 結算後股價（[0] 為初始股價），
 *       線條隨回合推進由左向右生長。</li>
 *   <li>尺寸變更自動重繪（Canvas 隨 Region 拉伸），不需呼叫端處理。</li>
 * </ul>
 *
 * <p>所有方法皆應在 FX Application Thread 上呼叫。</p>
 */
public final class PriceChartView extends Region {

    public static final Color BACKGROUND = Color.web("#181A20");

    private static final Color GRID = Color.web("#2C303A");
    private static final Color AXIS_TEXT = Color.web("#9AA0AE");
    private static final Color EMPTY_TEXT = Color.web("#6B7280");

    /** 11 社固定配色（深色底上可辨識），索引即 companyId。 */
    private static final Color[] COMPANY_COLORS = {
            Color.web("#4FC3F7"), // 0 HYBE-X
            Color.web("#FF8A65"), // 1 SM-Lab
            Color.web("#AED581"), // 2 JYP-Star
            Color.web("#FFD54F"), // 3 YG-Black
            Color.web("#BA68C8"), // 4 Kakao-Melon
            Color.web("#4DB6AC"), // 5 CJ-Mnet
            Color.web("#F06292"), // 6 CUBE-CubeX
            Color.web("#90A4AE"), // 7 FNC-BandLive
            Color.web("#DCE775"), // 8 Blitzway
            Color.web("#7986CB"), // 9 RBW-VocalHaus
            Color.web("#FFB74D")  // 10 Fantagio
    };

    private static final double MARGIN_LEFT = 58;
    private static final double MARGIN_RIGHT = 26;
    private static final double MARGIN_TOP = 20;
    private static final double MARGIN_BOTTOM = 36;
    private static final int GRID_ROWS = 5;

    private final Canvas canvas = new Canvas(680, 440);
    private String fontFamily;
    private List<float[]> priceHistory = List.of();
    private int focusCompanyId = -1;
    private int highlightedCompanyId = -1;
    private int hoverRound = -1;
    private boolean top5Only;

    public PriceChartView() {
        getChildren().add(canvas);
        setPrefSize(680, 440);
        setMinSize(280, 240);
        widthProperty().addListener((obs, oldW, newW) -> {
            canvas.setWidth(Math.max(1, newW.doubleValue()));
            redraw();
        });
        heightProperty().addListener((obs, oldH, newH) -> {
            canvas.setHeight(Math.max(1, newH.doubleValue()));
            redraw();
        });
        canvas.setOnMouseMoved(e -> updateHover(e.getX()));
        canvas.setOnMouseExited(e -> showHoverAtRound(-1));
    }

    /** 設定繪圖字型家族（如 Microsoft JhengHei）；null 用系統預設。 */
    public void setFontFamily(String fontFamily) {
        this.fontFamily = fontFamily;
        redraw();
    }

    private Font font(double size) {
        return fontFamily == null ? Font.font(size) : Font.font(fontFamily, size);
    }

    private Font boldFont(double size) {
        return Font.font(fontFamily, FontWeight.BOLD, size);
    }

    /** 公司固定配色，供排行榜／大廳卡片共用同一色票。 */
    public static Color colorFor(int companyId) {
        if (companyId < 0 || companyId >= COMPANY_COLORS.length) {
            return AXIS_TEXT;
        }
        return COMPANY_COLORS[companyId];
    }

    /** 公司配色的 CSS hex（#RRGGBB），供 inline style 使用。 */
    public static String colorCss(int companyId) {
        Color c = colorFor(companyId);
        return String.format("#%02X%02X%02X",
                (int) Math.round(c.getRed() * 255),
                (int) Math.round(c.getGreen() * 255),
                (int) Math.round(c.getBlue() * 255));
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
        redraw();
    }

    /** {@link #setData(List, int, boolean)} 的陣列版本（對應 JOIN_RESULT 的 float[][]）。 */
    public void setData(float[][] priceHistory, int focusCompanyId, boolean top5Only) {
        setData(priceHistory == null ? null : Arrays.asList(priceHistory),
                focusCompanyId, top5Only);
    }

    /** 排行榜聯動高亮（次粗線）；-1 清除。高亮公司不受 top5Only 過濾。 */
    public void setHighlightedCompanyId(int companyId) {
        this.highlightedCompanyId = companyId;
        redraw();
    }

    /** 顯示指定回合的 hover 參考線與股價浮動框；-1 隱藏。 */
    public void showHoverAtRound(int round) {
        this.hoverRound = round;
        redraw();
    }

    private void updateHover(double mouseX) {
        if (priceHistory.isEmpty()) {
            showHoverAtRound(-1);
            return;
        }
        double plotW = Math.max(10, canvas.getWidth() - MARGIN_LEFT - MARGIN_RIGHT);
        int maxRound = Math.max(GameConfig.TOTAL_ROUNDS, priceHistory.size() - 1);
        double ratio = (mouseX - MARGIN_LEFT) / plotW;
        int round = (int) Math.round(ratio * maxRound);
        round = Math.max(0, Math.min(priceHistory.size() - 1, round));
        if (round != hoverRound) {
            showHoverAtRound(round);
        }
    }

    private void redraw() {
        double width = canvas.getWidth();
        double height = canvas.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        GraphicsContext gc = canvas.getGraphicsContext2D();
        gc.setFill(BACKGROUND);
        gc.fillRect(0, 0, width, height);

        List<Integer> visible = visibleCompanies();
        if (visible.isEmpty() || !hasAnyPoint(visible)) {
            gc.setFill(EMPTY_TEXT);
            gc.setFont(font(15));
            String text = "尚無股價資料，等待回合結算…";
            gc.fillText(text, (width - textWidth(text, gc.getFont())) / 2, height / 2);
            return;
        }

        double plotX = MARGIN_LEFT;
        double plotY = MARGIN_TOP;
        double plotW = Math.max(10, width - MARGIN_LEFT - MARGIN_RIGHT);
        double plotH = Math.max(10, height - MARGIN_TOP - MARGIN_BOTTOM);
        int maxRound = Math.max(GameConfig.TOTAL_ROUNDS, priceHistory.size() - 1);

        double[] range = priceRange(visible);
        double minPrice = range[0];
        double maxPrice = range[1];

        drawGridAndAxes(gc, plotX, plotY, plotW, plotH, maxRound, minPrice, maxPrice);

        // 先畫非 focus（半透明細線），再畫排行榜高亮（次粗），最後 focus。
        for (int companyId : visible) {
            if (companyId != focusCompanyId && companyId != highlightedCompanyId) {
                drawSeries(gc, companyId, 0, plotX, plotY, plotW, plotH,
                        maxRound, minPrice, maxPrice);
            }
        }
        if (highlightedCompanyId >= 0 && highlightedCompanyId != focusCompanyId
                && visible.contains(highlightedCompanyId)) {
            drawSeries(gc, highlightedCompanyId, 1, plotX, plotY, plotW, plotH,
                    maxRound, minPrice, maxPrice);
        }
        if (focusCompanyId >= 0 && visible.contains(focusCompanyId)) {
            drawSeries(gc, focusCompanyId, 2, plotX, plotY, plotW, plotH,
                    maxRound, minPrice, maxPrice);
        }
        if (hoverRound >= 0 && hoverRound < priceHistory.size()) {
            drawHover(gc, visible, plotX, plotY, plotW, plotH,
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
            // NaN 視為最低，避免資料缺漏的公司被排進前 5（Float.compare 將 NaN 視為最大）。
            float pa = priceAt(latest, a);
            float pb = priceAt(latest, b);
            if (Float.isNaN(pa) || Float.isNaN(pb)) {
                if (Float.isNaN(pa) && Float.isNaN(pb)) {
                    return Integer.compare(a, b);
                }
                return Float.isNaN(pa) ? 1 : -1;
            }
            int cmp = Float.compare(pb, pa);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        List<Integer> top = new ArrayList<>(ranked.subList(0, Math.min(5, ranked.size())));
        if (focusCompanyId >= 0 && focusCompanyId < n && !top.contains(focusCompanyId)) {
            top.add(focusCompanyId);
        }
        if (highlightedCompanyId >= 0 && highlightedCompanyId < n
                && !top.contains(highlightedCompanyId)) {
            top.add(highlightedCompanyId);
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

    private void drawGridAndAxes(GraphicsContext gc, double plotX, double plotY,
                                 double plotW, double plotH,
                                 int maxRound, double minPrice, double maxPrice) {
        Font axisFont = font(11);
        gc.setFont(axisFont);
        gc.setLineWidth(1.0);

        // 水平格線 + 股價刻度
        for (int i = 0; i <= GRID_ROWS; i++) {
            double y = plotY + plotH * i / GRID_ROWS;
            gc.setStroke(GRID);
            gc.strokeLine(plotX, y, plotX + plotW, y);
            double price = maxPrice - (maxPrice - minPrice) * i / GRID_ROWS;
            String label = String.format("%.0f", price);
            gc.setFill(AXIS_TEXT);
            gc.fillText(label, plotX - textWidth(label, axisFont) - 8, y + 4);
        }

        // 垂直格線 + 回合刻度（R0..R12）
        for (int round = 0; round <= maxRound; round++) {
            double x = xForRound(round, plotX, plotW, maxRound);
            gc.setStroke(GRID);
            gc.strokeLine(x, plotY, x, plotY + plotH);
            String label = "R" + round;
            gc.setFill(AXIS_TEXT);
            gc.fillText(label, x - textWidth(label, axisFont) / 2, plotY + plotH + 16);
        }

        // 軸標題
        Font titleFont = boldFont(11);
        gc.setFill(AXIS_TEXT);
        gc.setFont(titleFont);
        gc.fillText("股價", 6, plotY - 6);
        String xTitle = "回合";
        gc.fillText(xTitle, plotX + plotW - textWidth(xTitle, titleFont),
                plotY + plotH + 30);
    }

    private void drawSeries(GraphicsContext gc, int companyId, int emphasis,
                            double plotX, double plotY, double plotW, double plotH,
                            int maxRound, double minPrice, double maxPrice) {
        boolean focus = emphasis == 2;
        Color base = colorFor(companyId);
        Color color = emphasis > 0 ? base
                : Color.color(base.getRed(), base.getGreen(), base.getBlue(), 110.0 / 255.0);
        gc.setStroke(color);
        gc.setFill(color);
        gc.setLineWidth(focus ? 3.5 : emphasis == 1 ? 2.4 : 1.2);
        gc.setLineCap(StrokeLineCap.ROUND);
        gc.setLineJoin(StrokeLineJoin.ROUND);

        double prevX = 0;
        double prevY = 0;
        boolean hasPrev = false;
        double lastX = 0;
        double lastY = 0;
        float lastPrice = Float.NaN;

        for (int round = 0; round < priceHistory.size(); round++) {
            float price = priceAt(priceHistory.get(round), companyId);
            if (!Float.isFinite(price)) {
                hasPrev = false;
                continue;
            }
            double x = xForRound(round, plotX, plotW, maxRound);
            double y = yForPrice(price, plotY, plotH, minPrice, maxPrice);
            if (hasPrev) {
                gc.strokeLine(prevX, prevY, x, y);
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
        double r = focus ? 4 : emphasis == 1 ? 3 : 2;
        gc.fillOval(lastX - r, lastY - r, r * 2, r * 2);
        if (focus) {
            String name = companyId < GameConfig.COMPANY_NAMES.length
                    ? GameConfig.COMPANY_NAMES[companyId] : ("#" + companyId);
            String label = String.format("%s  %.1f", name, lastPrice);
            Font labelFont = boldFont(13);
            gc.setFont(labelFont);
            double textW = textWidth(label, labelFont);
            double labelX = lastX + 10;
            if (labelX + textW > canvas.getWidth() - 4) {
                labelX = Math.max(4, lastX - textW - 10);
            }
            double labelY = Math.max(16, Math.min(canvas.getHeight() - 4, lastY + 4));
            // 深色描邊底，提升標籤在線條上的可讀性。
            gc.setFill(Color.color(0x18 / 255.0, 0x1A / 255.0, 0x20 / 255.0, 200.0 / 255.0));
            gc.fillRoundRect(labelX - 4, labelY - 14, textW + 8, 20, 6, 6);
            gc.setFill(base);
            gc.fillText(label, labelX, labelY);
        }
    }

    private void drawHover(GraphicsContext gc, List<Integer> visible,
                           double plotX, double plotY, double plotW, double plotH,
                           int maxRound, double minPrice, double maxPrice) {
        float[] row = priceHistory.get(hoverRound);
        if (row == null) {
            return;
        }
        double x = xForRound(hoverRound, plotX, plotW, maxRound);
        gc.setStroke(Color.web("#E8EAF0", 0.55));
        gc.setLineWidth(1.0);
        gc.strokeLine(x, plotY, x, plotY + plotH);
        List<Integer> sorted = new ArrayList<>(visible);
        sorted.sort((a, b) -> Float.compare(priceAt(row, b), priceAt(row, a)));
        List<String> lines = new ArrayList<>();
        lines.add("Round " + hoverRound);
        for (int id : sorted) {
            float v = priceAt(row, id);
            if (Float.isFinite(v)) {
                lines.add(String.format("%s  %.2f", GameConfig.COMPANY_NAMES[id], v));
            }
        }
        Font f = font(11);
        gc.setFont(f);
        double w = 0;
        for (String line : lines) {
            w = Math.max(w, textWidth(line, f));
        }
        double boxW = w + 16;
        double boxH = lines.size() * 15 + 10;
        double boxX = x + 10;
        if (boxX + boxW > canvas.getWidth() - 4) {
            boxX = Math.max(4, x - boxW - 10);
        }
        double boxY = Math.max(4, Math.min(canvas.getHeight() - boxH - 4, plotY + 6));
        gc.setFill(Color.color(0x12 / 255.0, 0x14 / 255.0, 0x1A / 255.0, 0.92));
        gc.fillRoundRect(boxX, boxY, boxW, boxH, 8, 8);
        gc.setStroke(GRID);
        gc.strokeRoundRect(boxX, boxY, boxW, boxH, 8, 8);
        for (int i = 0; i < lines.size(); i++) {
            gc.setFill(i == 0 ? Color.web("#E8EAF0") : AXIS_TEXT);
            gc.fillText(lines.get(i), boxX + 8, boxY + 18 + i * 15);
        }
        // hover 回合各可見公司點位
        for (int id : visible) {
            float v = priceAt(row, id);
            if (Float.isFinite(v)) {
                double y = yForPrice(v, plotY, plotH, minPrice, maxPrice);
                gc.setFill(colorFor(id));
                gc.fillOval(x - 2.5, y - 2.5, 5, 5);
            }
        }
    }

    private static double textWidth(String text, Font font) {
        Text measure = new Text(text);
        measure.setFont(font);
        return measure.getLayoutBounds().getWidth();
    }

    private static double xForRound(int round, double plotX, double plotW, int maxRound) {
        return plotX + plotW * round / Math.max(1, maxRound);
    }

    private static double yForPrice(double price, double plotY, double plotH,
                                    double minPrice, double maxPrice) {
        double ratio = (price - minPrice) / (maxPrice - minPrice);
        return plotY + plotH * (1.0 - ratio);
    }

    private static float priceAt(float[] row, int companyId) {
        if (row == null || companyId < 0 || companyId >= row.length) {
            return Float.NaN;
        }
        return row[companyId];
    }
}
