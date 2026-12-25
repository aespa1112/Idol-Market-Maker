package com.idolmarketmaker.common;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Length-Prefixed 二進位通訊協定（規格 §5）。
 *
 * <p>幀格式（固定 6B 標頭）：{@code [payloadLen: int][packetId: short][payload]}，
 * payloadLen 不含標頭。字串一律 Java modified UTF-8（writeUTF/readUTF，含 2B 長度前綴），
 * 並限制編碼後位元組長度：playerName &le; 64B、headline &le; 256B、
 * message &le; 512B、reason &le; 256B。</p>
 *
 * <p>錯誤處理分工：encode 路徑的參數錯誤拋 {@link IllegalArgumentException}
 * （呼叫端程式錯誤）；decode／read 路徑的結構錯誤拋 {@link ProtocolException}
 * （errorCode = {@link #ERR_INVALID_PARAM}），伺服器可據此回 PKT_ERROR 或斷線。
 * 欄位值域（如 strategyId、ecoFlag、companyId、protoVer）不在本層攔截，
 * 由伺服器邏輯判定並回對應錯誤碼；本層僅驗證結構（陣列長度、字串上限、
 * payload 恰好消費完、playerName 控制字元）。</p>
 */
public final class Protocol {

    private Protocol() {
    }

    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_PAYLOAD = 8192;
    public static final int HEADER_BYTES = 6;

    // ---- 封包 ID（§5.2 表順序）----
    public static final int PKT_JOIN = 1;
    public static final int PKT_JOIN_RESULT = 2;
    public static final int PKT_LOBBY_STATE = 3;
    public static final int PKT_ROUND_START = 4;
    public static final int PKT_DECISION = 5;
    public static final int PKT_DECISION_ACK = 6;
    public static final int PKT_MODE_SWITCH = 7;
    public static final int PKT_MARKET_TICK = 8;
    public static final int PKT_NEWS_EVENT = 9;
    public static final int PKT_CHAT = 10;
    public static final int PKT_PLAYER_LEFT = 11;
    public static final int PKT_ERROR = 12;
    public static final int PKT_GAME_OVER = 13;
    public static final int PKT_HEARTBEAT = 14;
    /** v7.17：主動返回大廳（C→S，空負載）。舊版伺服器回 ERR_INVALID_PARAM。 */
    public static final int PKT_LEAVE = 15;
    /** v7.17：PKT_JOIN 的 companyId 特殊值＝純觀戰（不佔席次）。 */
    public static final int SPECTATOR_ID = -2;

    // ---- PKT_ERROR 錯誤碼（§5.1）----
    public static final int ERR_SEAT_TAKEN = 1;
    public static final int ERR_VERSION_MISMATCH = 2;
    public static final int ERR_NOT_HOST = 3;
    public static final int ERR_INVALID_PARAM = 4;
    public static final int ERR_RATE_LIMITED = 5;
    public static final int ERR_SERVER_SHUTDOWN = 6;
    public static final int ERR_SIMULATION_FAILED = 7;

    // ---- 字串編碼長度上限（bytes）----
    public static final int MAX_PLAYER_NAME_BYTES = 64;
    public static final int MAX_HEADLINE_BYTES = 256;
    public static final int MAX_MESSAGE_BYTES = 512;
    public static final int MAX_REASON_BYTES = 256;

    /** 一個完整幀：封包 ID 與 payload（不含標頭）。 */
    public record Frame(int packetId, byte[] payload) {
    }

    /** 協定結構錯誤，攜帶應回傳的 PKT_ERROR 錯誤碼。 */
    public static class ProtocolException extends IOException {
        private static final long serialVersionUID = 1L;

        public final int errorCode;

        public ProtocolException(int errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public ProtocolException(int errorCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
        }
    }

    // =====================================================================
    // 幀讀寫
    // =====================================================================

    /**
     * 組裝完整幀位元組。packetId 須在 1..15、payload 長度須 &le; 8192
     * （payload 為 null 視為空負載）。
     */
    public static byte[] encodeFrame(int packetId, byte[] payload) {
        if (packetId < PKT_JOIN || packetId > PKT_LEAVE) {
            throw new IllegalArgumentException("packetId out of range: " + packetId);
        }
        int len = (payload == null) ? 0 : payload.length;
        if (len > MAX_PAYLOAD) {
            throw new IllegalArgumentException("payload too large: " + len);
        }
        byte[] frame = new byte[HEADER_BYTES + len];
        frame[0] = (byte) (len >>> 24);
        frame[1] = (byte) (len >>> 16);
        frame[2] = (byte) (len >>> 8);
        frame[3] = (byte) len;
        frame[4] = (byte) (packetId >>> 8);
        frame[5] = (byte) packetId;
        if (len > 0) {
            System.arraycopy(payload, 0, frame, HEADER_BYTES, len);
        }
        return frame;
    }

    /** 寫出一幀並 flush（TCP_NODELAY 下即時送出）。 */
    public static void writeFrame(OutputStream out, int packetId, byte[] payload)
            throws IOException {
        out.write(encodeFrame(packetId, payload));
        out.flush();
    }

    /**
     * 讀取一幀。幀首即 EOF（對端正常關閉）回傳 null；
     * 標頭或 payload 中途 EOF 拋 {@link EOFException}；
     * payloadLen 不在 0..8192 或 packetId 不在 1..15 拋
     * {@link ProtocolException}（ERR_INVALID_PARAM），且不配置超大陣列。
     */
    public static Frame readFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        byte[] header = new byte[HEADER_BYTES];
        header[0] = (byte) first;
        readFully(in, header, 1, 3);
        int payloadLen = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16)
                | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "payloadLen out of range: " + payloadLen);
        }
        readFully(in, header, 4, 2);
        int packetId = ((header[4] & 0xFF) << 8) | (header[5] & 0xFF);
        if (packetId < PKT_JOIN || packetId > PKT_LEAVE) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "packetId out of range: " + packetId);
        }
        byte[] payload = new byte[payloadLen];
        readFully(in, payload, 0, payloadLen);
        return new Frame(packetId, payload);
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len)
            throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n < 0) {
                throw new EOFException("unexpected EOF mid-frame");
            }
            read += n;
        }
    }

    // =====================================================================
    // 字串驗證
    // =====================================================================

    /** modified UTF-8 編碼後位元組長度（不含 2B 長度前綴）。 */
    public static int modifiedUtf8Length(String s) {
        if (s == null) {
            throw new IllegalArgumentException("string must not be null");
        }
        int len = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 0) {
                len += 2;
            } else if (c < 0x80) {
                len += 1;
            } else if (c < 0x800) {
                len += 2;
            } else {
                len += 3;
            }
        }
        return len;
    }

    /**
     * 驗證 playerName：非 null／非空、modified UTF-8 &le; 64B、
     * 拒絕控制字元 U+0000–U+001F 與 U+007F。違規拋 ProtocolException(ERR_INVALID_PARAM)。
     */
    public static void validatePlayerName(String name) throws ProtocolException {
        if (name == null || name.isEmpty()) {
            throw new ProtocolException(ERR_INVALID_PARAM, "playerName must not be empty");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                throw new ProtocolException(ERR_INVALID_PARAM,
                        "playerName contains control character U+"
                                + String.format("%04X", (int) c));
            }
        }
        if (modifiedUtf8Length(name) > MAX_PLAYER_NAME_BYTES) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "playerName exceeds " + MAX_PLAYER_NAME_BYTES + " bytes");
        }
    }

    // =====================================================================
    // 各封包 record 與 encode/decode（欄位順序照 §5.2）
    // =====================================================================

    /** PKT_JOIN：companyId 0..10、-1 隨機分配、-2 純觀戰（v7.17），值域由伺服器判定。 */
    public record Join(int protoVer, int companyId, String playerName) {
    }

    public static byte[] encodeJoin(Join p) {
        requireNonNull(p, "Join");
        try {
            validatePlayerName(p.playerName());
        } catch (ProtocolException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        return build(out -> {
            out.writeInt(p.protoVer());
            out.writeInt(p.companyId());
            out.writeUTF(p.playerName());
        });
    }

    public static Join decodeJoin(byte[] payload) throws IOException {
        DataInputStream in = open(payload);
        int protoVer = in.readInt();
        int companyId = in.readInt();
        String playerName = readLimitedUtf(in, MAX_PLAYER_NAME_BYTES, "playerName");
        requireFullyConsumed(in);
        validatePlayerName(playerName);
        return new Join(protoVer, companyId, playerName);
    }

    /**
     * PKT_JOIN_RESULT：cash 長度 11；priceHistory 列數 historyLen &le; 13、每列 11
     * （[0] 為初始股價，[k] 為 Round k 結算後股價）。priceHistory 為 null 視為空歷史。
     */
    public record JoinResult(boolean ok, int assignedId, boolean isHost, int round,
                             int remainMs, int activeMode, int fanCount,
                             float[] cash, float[][] priceHistory) {
    }

    public static byte[] encodeJoinResult(JoinResult p) {
        requireNonNull(p, "JoinResult");
        requireLength(p.cash(), GameConfig.NUM_COMPANIES, "cash");
        float[][] history = (p.priceHistory() == null) ? new float[0][] : p.priceHistory();
        if (history.length > GameConfig.TOTAL_ROUNDS + 1) {
            throw new IllegalArgumentException("historyLen > 13: " + history.length);
        }
        for (float[] row : history) {
            requireLength(row, GameConfig.NUM_COMPANIES, "priceHistory row");
        }
        return build(out -> {
            out.writeBoolean(p.ok());
            out.writeInt(p.assignedId());
            out.writeBoolean(p.isHost());
            out.writeInt(p.round());
            out.writeInt(p.remainMs());
            out.writeInt(p.activeMode());
            out.writeInt(p.fanCount());
            for (float v : p.cash()) {
                out.writeFloat(v);
            }
            out.writeInt(history.length);
            for (float[] row : history) {
                for (float v : row) {
                    out.writeFloat(v);
                }
            }
        });
    }

    public static JoinResult decodeJoinResult(byte[] payload) throws IOException {
        DataInputStream in = open(payload);
        boolean ok = in.readBoolean();
        int assignedId = in.readInt();
        boolean isHost = in.readBoolean();
        int round = in.readInt();
        int remainMs = in.readInt();
        int activeMode = in.readInt();
        int fanCount = in.readInt();
        float[] cash = readFloats(in, GameConfig.NUM_COMPANIES);
        int historyLen = in.readInt();
        if (historyLen < 0 || historyLen > GameConfig.TOTAL_ROUNDS + 1) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "historyLen out of range: " + historyLen);
        }
        float[][] history = new float[historyLen][];
        for (int i = 0; i < historyLen; i++) {
            history[i] = readFloats(in, GameConfig.NUM_COMPANIES);
        }
        requireFullyConsumed(in);
        return new JoinResult(ok, assignedId, isHost, round, remainMs,
                activeMode, fanCount, cash, history);
    }

    /**
     * PKT_LOBBY_STATE：seatType 長度 11（0 空位／1 真人／2 AI 接管），
     * playerNames 長度 11；null 名稱編碼為空字串 ""（嚴禁 writeUTF(null)）。
     */
    public record LobbyState(int hostCompanyId, byte[] seatType, String[] playerNames) {
    }

    public static byte[] encodeLobbyState(LobbyState p) {
        requireNonNull(p, "LobbyState");
        if (p.seatType() == null || p.seatType().length != GameConfig.NUM_COMPANIES) {
            throw new IllegalArgumentException("seatType length must be 11");
        }
        if (p.playerNames() == null || p.playerNames().length != GameConfig.NUM_COMPANIES) {
            throw new IllegalArgumentException("playerNames length must be 11");
        }
        for (String name : p.playerNames()) {
            checkLobbyName(name);
        }
        return build(out -> {
            out.writeInt(p.hostCompanyId());
            out.write(p.seatType());
            for (String name : p.playerNames()) {
                out.writeUTF(name == null ? "" : name);
            }
        });
    }

    public static LobbyState decodeLobbyState(byte[] payload) throws IOException {
        DataInputStream in = open(payload);
        int hostCompanyId = in.readInt();
        byte[] seatType = new byte[GameConfig.NUM_COMPANIES];
        in.readFully(seatType);
        String[] playerNames = new String[GameConfig.NUM_COMPANIES];
        for (int i = 0; i < playerNames.length; i++) {
            playerNames[i] = readLimitedUtf(in, MAX_PLAYER_NAME_BYTES, "playerNames");
            if (!playerNames[i].isEmpty()) {
                validatePlayerName(playerNames[i]);
            }
        }
        requireFullyConsumed(in);
        return new LobbyState(hostCompanyId, seatType, playerNames);
    }

    /**
     * PKT_ROUND_START（payload 12B，v7.16 起含 activeMode）。
     * activeMode 為本回合實際生效的算力模式（0 單核／1 多核），
     * 使非房主與中途加入者在回合開始即同步模式標籤，
     * 不必等 PKT_MARKET_TICK 才修正。
     */
    public record RoundStart(int round, int windowMs, int activeMode) {
    }

    public static byte[] encodeRoundStart(RoundStart p) {
        requireNonNull(p, "RoundStart");
        return build(out -> {
            out.writeInt(p.round());
            out.writeInt(p.windowMs());
            out.writeInt(p.activeMode());
        });
    }

    public static RoundStart decodeRoundStart(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 12, "PKT_ROUND_START");
        RoundStart p = new RoundStart(in.readInt(), in.readInt(), in.readInt());
        requireFullyConsumed(in);
        return p;
    }

    /**
     * PKT_DECISION（payload 17B，ecoFlag 以 byte 傳輸）。
     * budget／quality 的 NaN、Infinity 與值域由伺服器判定（ERR_INVALID_PARAM 或裁剪），
     * 本層不攔截有限值超範圍。
     */
    public record DecisionPacket(int companyId, float budget, float quality,
                                 int strategyId, int ecoFlag) {
    }

    public static byte[] encodeDecision(DecisionPacket p) {
        requireNonNull(p, "DecisionPacket");
        if (p.ecoFlag() < Byte.MIN_VALUE || p.ecoFlag() > Byte.MAX_VALUE) {
            throw new IllegalArgumentException("ecoFlag does not fit in byte: " + p.ecoFlag());
        }
        return build(out -> {
            out.writeInt(p.companyId());
            out.writeFloat(p.budget());
            out.writeFloat(p.quality());
            out.writeInt(p.strategyId());
            out.writeByte(p.ecoFlag());
        });
    }

    public static DecisionPacket decodeDecision(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 17, "PKT_DECISION");
        DecisionPacket p = new DecisionPacket(
                in.readInt(), in.readFloat(), in.readFloat(), in.readInt(), in.readByte());
        requireFullyConsumed(in);
        return p;
    }

    /** PKT_DECISION_ACK（payload 13B）：clampedQuality 為最終生效值 qualityEffective。 */
    public record DecisionAck(int acceptedRound, boolean queuedForNext,
                              float clampedBudget, float clampedQuality) {
    }

    public static byte[] encodeDecisionAck(DecisionAck p) {
        requireNonNull(p, "DecisionAck");
        return build(out -> {
            out.writeInt(p.acceptedRound());
            out.writeBoolean(p.queuedForNext());
            out.writeFloat(p.clampedBudget());
            out.writeFloat(p.clampedQuality());
        });
    }

    public static DecisionAck decodeDecisionAck(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 13, "PKT_DECISION_ACK");
        DecisionAck p = new DecisionAck(
                in.readInt(), in.readBoolean(), in.readFloat(), in.readFloat());
        requireFullyConsumed(in);
        return p;
    }

    /** PKT_MODE_SWITCH（payload 4B）：parallelMode 0 單執行緒／1 多執行緒，值域由伺服器判定。 */
    public record ModeSwitch(int parallelMode) {
    }

    public static byte[] encodeModeSwitch(ModeSwitch p) {
        requireNonNull(p, "ModeSwitch");
        return build(out -> out.writeInt(p.parallelMode()));
    }

    public static ModeSwitch decodeModeSwitch(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 4, "PKT_MODE_SWITCH");
        ModeSwitch p = new ModeSwitch(in.readInt());
        requireFullyConsumed(in);
        return p;
    }

    /** PKT_MARKET_TICK（payload 148B）：cash／prices／revenues 各長度 11。 */
    public record MarketTick(int round, int activeMode, int fanCount,
                             float[] cash, float[] prices, float[] revenues,
                             float computeMs) {
    }

    public static byte[] encodeMarketTick(MarketTick p) {
        requireNonNull(p, "MarketTick");
        requireLength(p.cash(), GameConfig.NUM_COMPANIES, "cash");
        requireLength(p.prices(), GameConfig.NUM_COMPANIES, "prices");
        requireLength(p.revenues(), GameConfig.NUM_COMPANIES, "revenues");
        return build(out -> {
            out.writeInt(p.round());
            out.writeInt(p.activeMode());
            out.writeInt(p.fanCount());
            for (float v : p.cash()) {
                out.writeFloat(v);
            }
            for (float v : p.prices()) {
                out.writeFloat(v);
            }
            for (float v : p.revenues()) {
                out.writeFloat(v);
            }
            out.writeFloat(p.computeMs());
        });
    }

    public static MarketTick decodeMarketTick(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 148, "PKT_MARKET_TICK");
        int round = in.readInt();
        int activeMode = in.readInt();
        int fanCount = in.readInt();
        float[] cash = readFloats(in, GameConfig.NUM_COMPANIES);
        float[] prices = readFloats(in, GameConfig.NUM_COMPANIES);
        float[] revenues = readFloats(in, GameConfig.NUM_COMPANIES);
        float computeMs = in.readFloat();
        requireFullyConsumed(in);
        return new MarketTick(round, activeMode, fanCount, cash, prices, revenues, computeMs);
    }

    /** PKT_NEWS_EVENT：headline modified UTF-8 &le; 256B。 */
    public record NewsEvent(int targetCompanyId, String headline) {
    }

    public static byte[] encodeNewsEvent(NewsEvent p) {
        requireNonNull(p, "NewsEvent");
        requireStringWithin(p.headline(), MAX_HEADLINE_BYTES, "headline");
        return build(out -> {
            out.writeInt(p.targetCompanyId());
            out.writeUTF(p.headline());
        });
    }

    public static NewsEvent decodeNewsEvent(byte[] payload) throws IOException {
        DataInputStream in = open(payload);
        int targetCompanyId = in.readInt();
        String headline = readLimitedUtf(in, MAX_HEADLINE_BYTES, "headline");
        requireFullyConsumed(in);
        return new NewsEvent(targetCompanyId, headline);
    }

    /**
     * PKT_CHAT：message modified UTF-8 &le; 512B。
     * senderCompanyId = -1 僅限伺服器系統公告，client 冒用由伺服器判定。
     */
    public record Chat(int senderCompanyId, String message) {
    }

    public static byte[] encodeChat(Chat p) {
        requireNonNull(p, "Chat");
        requireStringWithin(p.message(), MAX_MESSAGE_BYTES, "message");
        return build(out -> {
            out.writeInt(p.senderCompanyId());
            out.writeUTF(p.message());
        });
    }

    public static Chat decodeChat(byte[] payload) throws IOException {
        DataInputStream in = open(payload);
        int senderCompanyId = in.readInt();
        String message = readLimitedUtf(in, MAX_MESSAGE_BYTES, "message");
        requireFullyConsumed(in);
        return new Chat(senderCompanyId, message);
    }

    /** PKT_PLAYER_LEFT（payload 8B）：newHostId 無其他真人時為 -1。 */
    public record PlayerLeft(int companyId, int newHostId) {
    }

    public static byte[] encodePlayerLeft(PlayerLeft p) {
        requireNonNull(p, "PlayerLeft");
        return build(out -> {
            out.writeInt(p.companyId());
            out.writeInt(p.newHostId());
        });
    }

    public static PlayerLeft decodePlayerLeft(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 8, "PKT_PLAYER_LEFT");
        PlayerLeft p = new PlayerLeft(in.readInt(), in.readInt());
        requireFullyConsumed(in);
        return p;
    }

    /**
     * PKT_ERROR：reason modified UTF-8 &le; 256B。
     * encode 時超長 reason 截斷至合法 modified UTF-8 邊界（不拆 surrogate pair），
     * 而非拋錯——避免錯誤回報路徑本身再失敗；decode 則嚴格拒絕超長。
     * reason 為 null 視為空字串。
     */
    public record ErrorPacket(int errorCode, String reason) {
    }

    public static byte[] encodeError(ErrorPacket p) {
        requireNonNull(p, "ErrorPacket");
        String reason = truncateToModifiedUtf8(
                p.reason() == null ? "" : p.reason(), MAX_REASON_BYTES);
        return build(out -> {
            out.writeInt(p.errorCode());
            out.writeUTF(reason);
        });
    }

    public static ErrorPacket decodeError(byte[] payload) throws IOException {
        DataInputStream in = open(payload);
        int errorCode = in.readInt();
        String reason = readLimitedUtf(in, MAX_REASON_BYTES, "reason");
        requireFullyConsumed(in);
        return new ErrorPacket(errorCode, reason);
    }

    /** 便利方法：直接組 PKT_ERROR 的 payload（reason 超長截斷，見 encodeError）。 */
    public static byte[] errorPayload(int errorCode, String reason) {
        return encodeError(new ErrorPacket(errorCode, reason));
    }

    /** PKT_GAME_OVER（payload 132B）：三個陣列各長度 11。 */
    public record GameOver(int[] rankedCompanyIds, float[] finalPrices,
                           float[] cumulativeRevenues) {
    }

    public static byte[] encodeGameOver(GameOver p) {
        requireNonNull(p, "GameOver");
        if (p.rankedCompanyIds() == null
                || p.rankedCompanyIds().length != GameConfig.NUM_COMPANIES) {
            throw new IllegalArgumentException("rankedCompanyIds length must be 11");
        }
        requireLength(p.finalPrices(), GameConfig.NUM_COMPANIES, "finalPrices");
        requireLength(p.cumulativeRevenues(), GameConfig.NUM_COMPANIES, "cumulativeRevenues");
        return build(out -> {
            for (int id : p.rankedCompanyIds()) {
                out.writeInt(id);
            }
            for (float v : p.finalPrices()) {
                out.writeFloat(v);
            }
            for (float v : p.cumulativeRevenues()) {
                out.writeFloat(v);
            }
        });
    }

    public static GameOver decodeGameOver(byte[] payload) throws IOException {
        DataInputStream in = openFixed(payload, 132, "PKT_GAME_OVER");
        int[] ranked = new int[GameConfig.NUM_COMPANIES];
        for (int i = 0; i < ranked.length; i++) {
            ranked[i] = in.readInt();
        }
        float[] finalPrices = readFloats(in, GameConfig.NUM_COMPANIES);
        float[] cumulativeRevenues = readFloats(in, GameConfig.NUM_COMPANIES);
        requireFullyConsumed(in);
        return new GameOver(ranked, finalPrices, cumulativeRevenues);
    }

    /** PKT_HEARTBEAT：空負載。 */
    public static byte[] encodeHeartbeat() {
        return new byte[0];
    }

    public static void decodeHeartbeat(byte[] payload) throws IOException {
        if (payload == null || payload.length != 0) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "PKT_HEARTBEAT payload must be empty");
        }
    }

    /** PKT_LEAVE（v7.17）：空負載，釋放席次（AI 接管）或結束觀戰，連線保留回大廳。 */
    public static byte[] encodeLeave() {
        return new byte[0];
    }

    public static void decodeLeave(byte[] payload) throws IOException {
        if (payload == null || payload.length != 0) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "PKT_LEAVE payload must be empty");
        }
    }

    // =====================================================================
    // 內部工具
    // =====================================================================

    @FunctionalInterface
    private interface PayloadWriter {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] build(PayloadWriter writer) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writer.write(out);
        } catch (IOException e) {
            // ByteArrayOutputStream 不會失敗；writeUTF 僅在超過 65535B 時拋錯，
            // 而各字串欄位已先行驗證上限，走到這裡代表呼叫端參數錯誤。
            throw new IllegalArgumentException("failed to encode payload: " + e.getMessage(), e);
        }
        return bytes.toByteArray();
    }

    private static DataInputStream open(byte[] payload) throws ProtocolException {
        if (payload == null) {
            throw new ProtocolException(ERR_INVALID_PARAM, "payload must not be null");
        }
        return new DataInputStream(new ByteArrayInputStream(payload));
    }

    private static DataInputStream openFixed(byte[] payload, int expected, String name)
            throws ProtocolException {
        if (payload == null || payload.length != expected) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    name + " payload must be " + expected + " bytes, got "
                            + (payload == null ? "null" : payload.length));
        }
        return new DataInputStream(new ByteArrayInputStream(payload));
    }

    private static void requireFullyConsumed(DataInputStream in) throws IOException {
        if (in.available() != 0) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    "trailing bytes in payload: " + in.available());
        }
    }

    private static float[] readFloats(DataInputStream in, int n) throws IOException {
        float[] values = new float[n];
        for (int i = 0; i < n; i++) {
            values[i] = in.readFloat();
        }
        return values;
    }

    /**
     * 讀取 modified UTF-8 字串並強制編碼長度上限：先讀 2B 長度前綴檢查，
     * 再以 readUTF 解碼該段位元組（畸形編碼轉 ProtocolException）。
     */
    private static String readLimitedUtf(DataInputStream in, int maxBytes, String field)
            throws IOException {
        int len;
        try {
            len = in.readUnsignedShort();
        } catch (EOFException e) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    field + ": truncated UTF length prefix", e);
        }
        if (len > maxBytes) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    field + " exceeds " + maxBytes + " bytes: " + len);
        }
        byte[] raw = new byte[len];
        try {
            in.readFully(raw);
        } catch (EOFException e) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    field + ": truncated UTF bytes", e);
        }
        ByteArrayOutputStream framed = new ByteArrayOutputStream(len + 2);
        framed.write((len >>> 8) & 0xFF);
        framed.write(len & 0xFF);
        framed.write(raw, 0, len);
        try {
            return new DataInputStream(
                    new ByteArrayInputStream(framed.toByteArray())).readUTF();
        } catch (IOException e) {
            throw new ProtocolException(ERR_INVALID_PARAM,
                    field + ": malformed modified UTF-8", e);
        }
    }

    private static void requireNonNull(Object value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
    }

    private static void requireLength(float[] values, int expected, String field) {
        if (values == null || values.length != expected) {
            throw new IllegalArgumentException(
                    field + " length must be " + expected);
        }
    }

    private static void requireStringWithin(String s, int maxBytes, String field) {
        if (s == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }
        if (modifiedUtf8Length(s) > maxBytes) {
            throw new IllegalArgumentException(
                    field + " exceeds " + maxBytes + " bytes");
        }
    }

    private static void checkLobbyName(String name) {
        if (name == null || name.isEmpty()) {
            return;
        }
        try {
            validatePlayerName(name);
        } catch (ProtocolException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /** 截斷至 modified UTF-8 位元組上限內，不拆 surrogate pair。 */
    private static String truncateToModifiedUtf8(String s, int maxBytes) {
        if (modifiedUtf8Length(s) <= maxBytes) {
            return s;
        }
        int bytes = 0;
        int end = 0;
        while (end < s.length()) {
            char c = s.charAt(end);
            int charBytes = (c == 0) ? 2 : (c < 0x80) ? 1 : (c < 0x800) ? 2 : 3;
            // surrogate pair 兩字元合計 6B，須整對保留或整對捨棄
            if (Character.isHighSurrogate(c) && end + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(end + 1))) {
                if (bytes + 6 > maxBytes) {
                    break;
                }
                bytes += 6;
                end += 2;
                continue;
            }
            if (bytes + charBytes > maxBytes) {
                break;
            }
            bytes += charBytes;
            end++;
        }
        return s.substring(0, end);
    }
}
