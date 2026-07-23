package com.akaibo.orderbook.message;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderCodecTest {

    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(256));

    @Test
    void newOrderRoundTrip() {
        OrderCodec.encodeNewOrder(buffer, 0, 12345L, 7, 42,
            (byte) 1 /*SELL*/, (byte) 0 /*LIMIT*/, (byte) 2 /*FOK*/, OrderCodec.FLAG_POST_ONLY,
            10_000L, 250L, -99L);

        assertEquals(OrderCodec.MSG_NEW_ORDER, OrderCodec.msgType(buffer, 0));
        assertEquals(1, OrderCodec.side(buffer, 0));
        assertEquals(0, OrderCodec.orderType(buffer, 0));
        assertEquals(2, OrderCodec.timeInForce(buffer, 0));
        assertTrue(OrderCodec.isPostOnly(buffer, 0));
        assertEquals(12345L, OrderCodec.orderId(buffer, 0));
        assertEquals(7, OrderCodec.symbolId(buffer, 0));
        assertEquals(42, OrderCodec.ownerId(buffer, 0));
        assertEquals(10_000L, OrderCodec.price(buffer, 0));
        assertEquals(250L, OrderCodec.quantity(buffer, 0));
        assertEquals(-99L, OrderCodec.originTimestamp(buffer, 0));
    }

    @Test
    void postOnlyFlagAbsent() {
        OrderCodec.encodeNewOrder(buffer, 0, 1L, 0, 0,
            (byte) 0, (byte) 1, (byte) 0, (byte) 0, 100L, 1L, 1L);
        assertFalse(OrderCodec.isPostOnly(buffer, 0));
        assertEquals(1, OrderCodec.orderType(buffer, 0)); // MARKET
    }

    @Test
    void cancelRoundTrip() {
        OrderCodec.encodeCancel(buffer, 0, 777L, 3, 555L);
        assertEquals(OrderCodec.MSG_CANCEL, OrderCodec.msgType(buffer, 0));
        assertEquals(777L, OrderCodec.orderId(buffer, 0));
        assertEquals(3, OrderCodec.symbolId(buffer, 0));
        assertEquals(555L, OrderCodec.originTimestamp(buffer, 0));
    }

    @Test
    void reportRoundTrip() {
        OrderCodec.encodeReport(buffer, 0, 900L, 5, (byte) 1 /*PARTIALLY_FILLED*/,
            (byte) 0 /*NONE*/, 30L, 10_005L, 70L, 123_456_789L);

        assertEquals(OrderCodec.MSG_REPORT, OrderCodec.msgType(buffer, 0));
        assertEquals(1, OrderCodec.status(buffer, 0));
        assertEquals(0, OrderCodec.rejectReason(buffer, 0));
        assertEquals(900L, OrderCodec.orderId(buffer, 0));
        assertEquals(5, OrderCodec.symbolId(buffer, 0));
        assertEquals(30L, OrderCodec.filledQuantity(buffer, 0));
        assertEquals(10_005L, OrderCodec.lastTradePrice(buffer, 0));
        assertEquals(70L, OrderCodec.leavesQuantity(buffer, 0));
        assertEquals(123_456_789L, OrderCodec.originTimestamp(buffer, 0));
    }

    @Test
    void reportWithRejectReason() {
        OrderCodec.encodeReport(buffer, 0, 1L, 0, (byte) 4 /*REJECTED*/,
            (byte) 2 /*FOK_NOT_FILLABLE*/, 0L, 0L, 0L, 0L);
        assertEquals(4, OrderCodec.status(buffer, 0));
        assertEquals(2, OrderCodec.rejectReason(buffer, 0));
    }

    @Test
    void extremeValuesSurvive() {
        OrderCodec.encodeNewOrder(buffer, 0, Long.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE,
            (byte) 0, (byte) 0, (byte) 0, (byte) 0, Long.MAX_VALUE, Long.MAX_VALUE, Long.MIN_VALUE);
        assertEquals(Long.MAX_VALUE, OrderCodec.orderId(buffer, 0));
        assertEquals(Integer.MAX_VALUE, OrderCodec.symbolId(buffer, 0));
        assertEquals(Integer.MIN_VALUE, OrderCodec.ownerId(buffer, 0));
        assertEquals(Long.MAX_VALUE, OrderCodec.price(buffer, 0));
        assertEquals(Long.MIN_VALUE, OrderCodec.originTimestamp(buffer, 0));
    }

    @Test
    void encodeAtNonZeroOffsetLeavesNeighboursIntact() {
        final int offset = 64;
        buffer.putLong(offset - 8, 0x1122334455667788L);
        buffer.putLong(offset + OrderCodec.MESSAGE_LENGTH, 0x99AABBCCDDEEFF00L);

        OrderCodec.encodeNewOrder(buffer, offset, 5L, 1, 2,
            (byte) 0, (byte) 0, (byte) 0, (byte) 0, 500L, 9L, 111L);

        assertEquals(5L, OrderCodec.orderId(buffer, offset));
        assertEquals(500L, OrderCodec.price(buffer, offset));
        assertEquals(0x1122334455667788L, buffer.getLong(offset - 8));
        assertEquals(0x99AABBCCDDEEFF00L, buffer.getLong(offset + OrderCodec.MESSAGE_LENGTH));
    }

    @Test
    void messageFitsDeclaredLength() {
        assertEquals(56, OrderCodec.MESSAGE_LENGTH);
    }
}
