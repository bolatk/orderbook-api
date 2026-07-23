package com.akaibo.orderbook.aeron;

import com.akaibo.orderbook.engine.MatchResult;
import com.akaibo.orderbook.engine.MatchingEngine;
import com.akaibo.orderbook.engine.OrderStatus;
import com.akaibo.orderbook.engine.OrderType;
import com.akaibo.orderbook.engine.RejectReason;
import com.akaibo.orderbook.engine.Side;
import com.akaibo.orderbook.engine.TimeInForce;
import com.akaibo.orderbook.message.OrderCodec;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Матчинг-движок как {@link Agent} Agrona: один поток читает входящие сообщения из
 * ingress-подписки Aeron (новые заявки и отмены), прогоняет их через
 * {@link MatchingEngine} и публикует отчёт об исполнении в egress-публикацию.
 *
 * <p>Реализует принцип единственного писателя (single-writer): все стаканы живут
 * в одном потоке без блокировок.
 */
public final class MatchingEngineService implements Agent {

    private static final int FRAGMENT_LIMIT = 16;
    private static final int MAX_PUBLISH_SPINS = 2_000_000;

    private final MatchingEngine engine = new MatchingEngine();
    private final Subscription ingress;
    private final Publication egress;
    private final FragmentHandler fragmentHandler = this::onMessage;
    private final UnsafeBuffer outBuffer =
        new UnsafeBuffer(BufferUtil.allocateDirectAligned(OrderCodec.MESSAGE_LENGTH, 64));

    private long processedOrders;
    private long processedCancels;
    private long publishFailures;
    private long malformedMessages;

    public MatchingEngineService(final Subscription ingress, final Publication egress) {
        this.ingress = ingress;
        this.egress = egress;
    }

    @Override
    public int doWork() {
        return ingress.poll(fragmentHandler, FRAGMENT_LIMIT);
    }

    @Override
    public String roleName() {
        return "matching-engine";
    }

    private void onMessage(final DirectBuffer buffer, final int offset, final int length, final Header header) {
        if (length != OrderCodec.MESSAGE_LENGTH) {
            malformedMessages++; // битый/неполный кадр не должен ронять поток движка
            return;
        }
        switch (OrderCodec.msgType(buffer, offset)) {
            case OrderCodec.MSG_NEW_ORDER -> onNewOrder(buffer, offset);
            case OrderCodec.MSG_CANCEL -> onCancel(buffer, offset);
            default -> malformedMessages++;
        }
    }

    private void onNewOrder(final DirectBuffer buffer, final int offset) {
        final long orderId = OrderCodec.orderId(buffer, offset);
        final int symbolId = OrderCodec.symbolId(buffer, offset);
        final long origin = OrderCodec.originTimestamp(buffer, offset);

        final byte sideCode = OrderCodec.side(buffer, offset);
        final byte typeCode = OrderCodec.orderType(buffer, offset);
        final byte tifCode = OrderCodec.timeInForce(buffer, offset);
        // Валидируем коды перечислений до Enum.of(...) — иначе AIOOBE убил бы поток движка
        if (sideCode < 0 || sideCode > 1 || typeCode < 0 || typeCode > 1 || tifCode < 0 || tifCode > 2) {
            malformedMessages++;
            publishReject(orderId, symbolId, RejectReason.MALFORMED.code(), origin);
            return;
        }

        final int ownerId = OrderCodec.ownerId(buffer, offset);
        final Side side = Side.of(sideCode);
        final OrderType type = OrderType.of(typeCode);
        final TimeInForce tif = TimeInForce.of(tifCode);
        final boolean postOnly = OrderCodec.isPostOnly(buffer, offset);
        final long price = OrderCodec.price(buffer, offset);
        final long quantity = OrderCodec.quantity(buffer, offset);

        final MatchResult result = engine.process(
            symbolId, orderId, ownerId, side, type, tif, postOnly, price, quantity, null);
        publishReport(orderId, symbolId, result, origin);
        processedOrders++;
    }

    private void onCancel(final DirectBuffer buffer, final int offset) {
        final long orderId = OrderCodec.orderId(buffer, offset);
        final int symbolId = OrderCodec.symbolId(buffer, offset);
        final long origin = OrderCodec.originTimestamp(buffer, offset);

        final MatchResult result = engine.cancel(symbolId, orderId);
        publishReport(orderId, symbolId, result, origin);
        processedCancels++;
    }

    private void publishReport(final long orderId, final int symbolId,
                               final MatchResult result, final long origin) {
        OrderCodec.encodeReport(outBuffer, 0, orderId, symbolId,
            result.status().code(), result.rejectReason().code(),
            result.filledQuantity(), result.lastTradePrice(), result.leavesQuantity(), origin);
        offerEgress();
    }

    private void publishReject(final long orderId, final int symbolId,
                               final byte reasonCode, final long origin) {
        OrderCodec.encodeReport(outBuffer, 0, orderId, symbolId,
            OrderStatus.REJECTED.code(), reasonCode, 0, 0, 0, origin);
        offerEgress();
    }

    private void offerEgress() {
        int spins = 0;
        long offerResult;
        while ((offerResult = egress.offer(outBuffer, 0, OrderCodec.MESSAGE_LENGTH)) < 0) {
            if (offerResult == Publication.CLOSED || offerResult == Publication.MAX_POSITION_EXCEEDED) {
                publishFailures++;
                return;
            }
            if (++spins > MAX_PUBLISH_SPINS) {
                publishFailures++;
                return;
            }
            Thread.onSpinWait();
        }
    }

    public long processedOrders() {
        return processedOrders;
    }

    public long processedCancels() {
        return processedCancels;
    }

    public long publishFailures() {
        return publishFailures;
    }

    public long malformedMessages() {
        return malformedMessages;
    }

    public MatchingEngine engine() {
        return engine;
    }
}
