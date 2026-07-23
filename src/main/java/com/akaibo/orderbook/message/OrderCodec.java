package com.akaibo.orderbook.message;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import java.nio.ByteOrder;

/**
 * Бинарный протокол «по проводу» для заявок, отмен и отчётов об исполнении.
 *
 * <p>Раскладка фиксированная (56 байт), выровнена по 8 байт, поля пишутся напрямую
 * в off-heap буфер Agrona без сериализации — ключ к предсказуемо низкой задержке.
 * Порядок байт — little-endian. В продакшене такой ручной flyweight обычно заменяют
 * на сгенерированный <a href="https://github.com/aeron-io/simple-binary-encoding">SBE</a>.
 *
 * <pre>
 * NEW_ORDER (msgType=1)             CANCEL (msgType=3)          REPORT (msgType=2)
 *   0 byte msgType                    0 byte msgType              0 byte msgType
 *   1 byte side                       1 ... pad                  1 byte status
 *   2 byte orderType                                             2 byte rejectReason
 *   3 byte timeInForce
 *   4 byte flags (bit0 postOnly)
 *   8 long  orderId                   8 long  orderId            8 long  orderId
 *  16 long  price                                               16 long  filledQuantity
 *  24 long  quantity                                            24 long  lastTradePrice
 *  32 int   symbolId                 32 int   symbolId          32 int   symbolId
 *  36 int   ownerId
 *  40 long  originTimestampNanos     40 long  originTimestamp   40 long  originTimestamp (эхо)
 *  48 long  reserved                                            48 long  leavesQuantity
 * </pre>
 */
public final class OrderCodec {

    public static final ByteOrder BYTE_ORDER = ByteOrder.LITTLE_ENDIAN;
    public static final int MESSAGE_LENGTH = 56;

    public static final byte MSG_NEW_ORDER = 1;
    public static final byte MSG_REPORT = 2;
    public static final byte MSG_CANCEL = 3;

    public static final byte FLAG_POST_ONLY = 0x01;

    private static final int OFF_MSG_TYPE = 0;
    private static final int OFF_SIDE = 1;
    private static final int OFF_STATUS = 1;
    private static final int OFF_ORDER_TYPE = 2;
    private static final int OFF_REJECT_REASON = 2;
    private static final int OFF_TIF = 3;
    private static final int OFF_FLAGS = 4;
    private static final int OFF_ORDER_ID = 8;
    private static final int OFF_PRICE = 16;          // NEW_ORDER
    private static final int OFF_FILLED_QTY = 16;     // REPORT
    private static final int OFF_QUANTITY = 24;       // NEW_ORDER
    private static final int OFF_LAST_TRADE_PRICE = 24; // REPORT
    private static final int OFF_SYMBOL_ID = 32;
    private static final int OFF_OWNER_ID = 36;
    private static final int OFF_TIMESTAMP = 40;
    private static final int OFF_LEAVES_QTY = 48;     // REPORT

    private OrderCodec() {
    }

    // --- NEW_ORDER ---------------------------------------------------------

    public static void encodeNewOrder(final MutableDirectBuffer b, final int o,
                                      final long orderId, final int symbolId, final int ownerId,
                                      final byte side, final byte orderType, final byte timeInForce,
                                      final byte flags, final long price, final long quantity,
                                      final long originTimestampNanos) {
        b.putByte(o + OFF_MSG_TYPE, MSG_NEW_ORDER);
        b.putByte(o + OFF_SIDE, side);
        b.putByte(o + OFF_ORDER_TYPE, orderType);
        b.putByte(o + OFF_TIF, timeInForce);
        b.putByte(o + OFF_FLAGS, flags);
        b.putLong(o + OFF_ORDER_ID, orderId, BYTE_ORDER);
        b.putLong(o + OFF_PRICE, price, BYTE_ORDER);
        b.putLong(o + OFF_QUANTITY, quantity, BYTE_ORDER);
        b.putInt(o + OFF_SYMBOL_ID, symbolId, BYTE_ORDER);
        b.putInt(o + OFF_OWNER_ID, ownerId, BYTE_ORDER);
        b.putLong(o + OFF_TIMESTAMP, originTimestampNanos, BYTE_ORDER);
    }

    // --- CANCEL ------------------------------------------------------------

    public static void encodeCancel(final MutableDirectBuffer b, final int o,
                                    final long orderId, final int symbolId,
                                    final long originTimestampNanos) {
        b.putByte(o + OFF_MSG_TYPE, MSG_CANCEL);
        b.putLong(o + OFF_ORDER_ID, orderId, BYTE_ORDER);
        b.putInt(o + OFF_SYMBOL_ID, symbolId, BYTE_ORDER);
        b.putLong(o + OFF_TIMESTAMP, originTimestampNanos, BYTE_ORDER);
    }

    // --- REPORT ------------------------------------------------------------

    public static void encodeReport(final MutableDirectBuffer b, final int o,
                                    final long orderId, final int symbolId, final byte status,
                                    final byte rejectReason, final long filledQuantity,
                                    final long lastTradePrice, final long leavesQuantity,
                                    final long originTimestampNanos) {
        b.putByte(o + OFF_MSG_TYPE, MSG_REPORT);
        b.putByte(o + OFF_STATUS, status);
        b.putByte(o + OFF_REJECT_REASON, rejectReason);
        b.putLong(o + OFF_ORDER_ID, orderId, BYTE_ORDER);
        b.putLong(o + OFF_FILLED_QTY, filledQuantity, BYTE_ORDER);
        b.putLong(o + OFF_LAST_TRADE_PRICE, lastTradePrice, BYTE_ORDER);
        b.putInt(o + OFF_SYMBOL_ID, symbolId, BYTE_ORDER);
        b.putLong(o + OFF_TIMESTAMP, originTimestampNanos, BYTE_ORDER);
        b.putLong(o + OFF_LEAVES_QTY, leavesQuantity, BYTE_ORDER);
    }

    // --- Accessors ---------------------------------------------------------

    public static byte msgType(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_MSG_TYPE);
    }

    public static byte side(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_SIDE);
    }

    public static byte orderType(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_ORDER_TYPE);
    }

    public static byte timeInForce(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_TIF);
    }

    public static byte flags(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_FLAGS);
    }

    public static boolean isPostOnly(final DirectBuffer b, final int o) {
        return (b.getByte(o + OFF_FLAGS) & FLAG_POST_ONLY) != 0;
    }

    public static byte status(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_STATUS);
    }

    public static byte rejectReason(final DirectBuffer b, final int o) {
        return b.getByte(o + OFF_REJECT_REASON);
    }

    public static long orderId(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_ORDER_ID, BYTE_ORDER);
    }

    public static int symbolId(final DirectBuffer b, final int o) {
        return b.getInt(o + OFF_SYMBOL_ID, BYTE_ORDER);
    }

    public static int ownerId(final DirectBuffer b, final int o) {
        return b.getInt(o + OFF_OWNER_ID, BYTE_ORDER);
    }

    public static long price(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_PRICE, BYTE_ORDER);
    }

    public static long quantity(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_QUANTITY, BYTE_ORDER);
    }

    public static long filledQuantity(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_FILLED_QTY, BYTE_ORDER);
    }

    public static long lastTradePrice(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_LAST_TRADE_PRICE, BYTE_ORDER);
    }

    public static long leavesQuantity(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_LEAVES_QTY, BYTE_ORDER);
    }

    public static long originTimestamp(final DirectBuffer b, final int o) {
        return b.getLong(o + OFF_TIMESTAMP, BYTE_ORDER);
    }
}
