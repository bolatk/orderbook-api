package com.akaibo.orderbook.engine;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.akaibo.orderbook.engine.OrderType.LIMIT;
import static com.akaibo.orderbook.engine.OrderType.MARKET;
import static com.akaibo.orderbook.engine.Side.BUY;
import static com.akaibo.orderbook.engine.Side.SELL;
import static com.akaibo.orderbook.engine.TimeInForce.FOK;
import static com.akaibo.orderbook.engine.TimeInForce.GTC;
import static com.akaibo.orderbook.engine.TimeInForce.IOC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderBookTest {

    private final OrderBook book = new OrderBook();
    private final List<long[]> trades = new ArrayList<>();
    private final TradeListener listener = (taker, maker, price, qty) -> trades.add(new long[] {taker, maker, price, qty});

    /** Обычная лимитная GTC-заявка без владельца (STP выключен). */
    private MatchResult limit(long id, Side side, long price, long qty) {
        return book.process(id, 0, side, LIMIT, GTC, false, price, qty, listener);
    }

    // --- пустой стакан ---

    @Test
    void emptyBook() {
        assertEquals(-1, book.bestBid());
        assertEquals(-1, book.bestAsk());
        assertEquals(0, book.bidVolumeAt(100));
        assertEquals(0, book.bidLevels());
        assertEquals(0, book.openOrders());
    }

    // --- постановка в стакан ---

    @Test
    void restingBuyDoesNotCross() {
        MatchResult r = limit(1, BUY, 100, 5);
        assertEquals(OrderStatus.RESTING, r.status());
        assertEquals(0, r.filledQuantity());
        assertEquals(5, r.leavesQuantity());
        assertEquals(100, book.bestBid());
        assertEquals(5, book.bidVolumeAt(100));
        assertEquals(1, book.openOrders());
        assertTrue(trades.isEmpty());
    }

    @Test
    void restingSellDoesNotCross() {
        limit(1, BUY, 100, 5);
        MatchResult r = limit(2, SELL, 101, 3);
        assertEquals(OrderStatus.RESTING, r.status());
        assertEquals(101, book.bestAsk());
        assertEquals(100, book.bestBid());
    }

    // --- полное и частичное исполнение ---

    @Test
    void aggressorFullyFillsAtMakerPrice() {
        limit(1, SELL, 100, 5);
        MatchResult r = limit(2, BUY, 102, 5); // готов платить 102, торгуется по 100
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(5, r.filledQuantity());
        assertEquals(0, r.leavesQuantity());
        assertEquals(1, trades.size());
        assertEquals(2, trades.get(0)[0]);   // taker
        assertEquals(1, trades.get(0)[1]);   // maker
        assertEquals(100, trades.get(0)[2]); // цена мейкера
        assertEquals(5, trades.get(0)[3]);
        assertEquals(-1, book.bestAsk());
        assertEquals(0, book.openOrders());
    }

    @Test
    void partialFillRestsRemainder() {
        limit(1, SELL, 100, 3);
        MatchResult r = limit(2, BUY, 100, 5);
        assertEquals(OrderStatus.PARTIALLY_FILLED, r.status());
        assertEquals(3, r.filledQuantity());
        assertEquals(2, r.leavesQuantity());
        assertEquals(100, book.bestBid()); // остаток 2 встал бидом
        assertEquals(2, book.bidVolumeAt(100));
        assertEquals(-1, book.bestAsk());
    }

    // --- приоритет цена-время ---

    @Test
    void fifoWithinPriceLevel() {
        limit(1, SELL, 100, 2);
        limit(2, SELL, 100, 2); // тот же уровень, позже
        limit(3, BUY, 100, 3);
        assertEquals(2, trades.size());
        assertEquals(1, trades.get(0)[1]); // первым исполнился мейкер 1
        assertEquals(2, trades.get(1)[1]);
        assertEquals(2, trades.get(0)[3]);
        assertEquals(1, trades.get(1)[3]);
    }

    @Test
    void betterPriceFillsFirstAcrossLevels() {
        limit(1, SELL, 101, 5);
        limit(2, SELL, 100, 5); // лучшая цена
        MatchResult r = limit(3, BUY, 101, 6);
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(100, trades.get(0)[2]); // сначала по 100
        assertEquals(2, trades.get(0)[1]);
        assertEquals(101, trades.get(1)[2]); // затем по 101
        assertEquals(1, trades.get(1)[1]);
    }

    @Test
    void buySweepsMultipleAskLevels() {
        limit(1, SELL, 100, 2);
        limit(2, SELL, 101, 2);
        limit(3, SELL, 102, 2);
        MatchResult r = limit(4, BUY, 102, 6);
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(6, r.filledQuantity());
        assertEquals(3, trades.size());
        assertEquals(-1, book.bestAsk());
    }

    @Test
    void buyStopsAtLimitPrice() {
        limit(1, SELL, 100, 2);
        limit(2, SELL, 102, 2);
        MatchResult r = limit(3, BUY, 101, 5); // 102 не кроссует лимит 101
        assertEquals(OrderStatus.PARTIALLY_FILLED, r.status());
        assertEquals(2, r.filledQuantity());
        assertEquals(3, r.leavesQuantity());
        assertEquals(101, book.bestBid());   // остаток встал бидом
        assertEquals(102, book.bestAsk());   // 102 остался
    }

    @Test
    void sellSweepsMultipleBidLevels() {
        limit(1, BUY, 100, 2);
        limit(2, BUY, 99, 2);
        limit(3, BUY, 98, 2);
        MatchResult r = limit(4, SELL, 99, 3); // доступно 2@100 + 2@99 ≥ 3 → исполнится целиком
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(3, r.filledQuantity());
        assertEquals(100, trades.get(0)[2]); // сначала лучший бид 100
        assertEquals(99, trades.get(1)[2]);
        assertEquals(99, book.bestBid());    // на 99 остался 1
        assertEquals(1, book.bidVolumeAt(99));
    }

    @Test
    void nullListenerIsAllowed() {
        book.process(1, 0, SELL, LIMIT, GTC, false, 100, 5, null);
        MatchResult r = book.process(2, 0, BUY, LIMIT, GTC, false, 100, 5, null);
        assertEquals(OrderStatus.FILLED, r.status());
    }

    @Test
    void matchResultIsReused() {
        MatchResult a = limit(1, BUY, 100, 1);
        MatchResult b = limit(2, BUY, 99, 1);
        assertSame(a, b);
    }

    // --- MARKET ---

    @Test
    void marketBuyFillsWithoutResting() {
        limit(1, SELL, 100, 3);
        limit(2, SELL, 101, 3);
        MatchResult r = book.process(3, 0, BUY, MARKET, GTC, false, 0, 4, listener);
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(4, r.filledQuantity());
        assertEquals(-1, book.bestBid());  // агрессор не встал в стакан
        assertEquals(101, book.bestAsk()); // остаток 2 на 101
        assertEquals(1, book.openOrders());
    }

    @Test
    void marketPartialThenCanceledRemainder() {
        limit(1, SELL, 100, 3);
        MatchResult r = book.process(2, 0, BUY, MARKET, GTC, false, 0, 10, listener);
        assertEquals(OrderStatus.PARTIALLY_FILLED, r.status());
        assertEquals(3, r.filledQuantity());
        assertEquals(0, r.leavesQuantity()); // остаток отменён, не встал
        assertEquals(-1, book.bestBid());
        assertEquals(0, book.openOrders());
    }

    @Test
    void marketNoLiquidityIsCanceled() {
        MatchResult r = book.process(1, 0, BUY, MARKET, GTC, false, 0, 5, listener);
        assertEquals(OrderStatus.CANCELED, r.status());
        assertEquals(RejectReason.NO_LIQUIDITY, r.rejectReason());
        assertEquals(0, r.filledQuantity());
    }

    // --- IOC ---

    @Test
    void iocPartialDoesNotRest() {
        limit(1, SELL, 100, 3);
        MatchResult r = book.process(2, 0, BUY, LIMIT, IOC, false, 100, 5, listener);
        assertEquals(OrderStatus.PARTIALLY_FILLED, r.status());
        assertEquals(3, r.filledQuantity());
        assertEquals(0, r.leavesQuantity());
        assertEquals(-1, book.bestBid()); // остаток не встал
    }

    @Test
    void iocNoCrossIsCanceled() {
        limit(1, SELL, 101, 3);
        MatchResult r = book.process(2, 0, BUY, LIMIT, IOC, false, 100, 5, listener);
        assertEquals(OrderStatus.CANCELED, r.status());
        assertEquals(0, r.filledQuantity());
        assertEquals(-1, book.bestBid());
    }

    // --- FOK ---

    @Test
    void fokFullyFillableExecutes() {
        limit(1, SELL, 100, 3);
        limit(2, SELL, 101, 3);
        MatchResult r = book.process(3, 0, BUY, LIMIT, FOK, false, 101, 6, listener);
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(6, r.filledQuantity());
    }

    @Test
    void fokNotFillableIsRejectedAndBookUnchanged() {
        limit(1, SELL, 100, 3);
        MatchResult r = book.process(2, 0, BUY, LIMIT, FOK, false, 100, 5, listener);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.FOK_NOT_FILLABLE, r.rejectReason());
        assertEquals(0, r.filledQuantity());
        assertTrue(trades.isEmpty());
        assertEquals(3, book.askVolumeAt(100)); // стакан не тронут
    }

    // --- POST_ONLY ---

    @Test
    void postOnlyRestsWhenNotCrossing() {
        limit(1, SELL, 101, 3);
        MatchResult r = book.process(2, 0, BUY, LIMIT, GTC, true, 100, 5, listener);
        assertEquals(OrderStatus.RESTING, r.status());
        assertEquals(100, book.bestBid());
    }

    @Test
    void postOnlyRejectedWhenWouldCross() {
        limit(1, SELL, 100, 3);
        MatchResult r = book.process(2, 0, BUY, LIMIT, GTC, true, 100, 5, listener);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.POST_ONLY_WOULD_CROSS, r.rejectReason());
        assertTrue(trades.isEmpty());
        assertEquals(-1, book.bestBid());
    }

    // --- отмена ---

    @Test
    void cancelRemovesRestingOrder() {
        limit(1, BUY, 100, 5);
        MatchResult r = book.cancel(1);
        assertEquals(OrderStatus.CANCELED, r.status());
        assertEquals(5, r.leavesQuantity());
        assertEquals(-1, book.bestBid());
        assertEquals(0, book.openOrders());
    }

    @Test
    void cancelUnknownOrderIsRejected() {
        MatchResult r = book.cancel(999);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.UNKNOWN_ORDER, r.rejectReason());
    }

    @Test
    void canceledOrderNoLongerMatches() {
        limit(1, BUY, 100, 5);
        book.cancel(1);
        MatchResult r = book.process(2, 0, SELL, LIMIT, GTC, false, 100, 5, listener);
        assertEquals(OrderStatus.RESTING, r.status()); // встречный бид отменён → продажа встала
        assertTrue(trades.isEmpty());
        assertEquals(100, book.bestAsk());
    }

    // --- self-trade prevention ---

    @Test
    void selfTradeIsPreventedForSameOwner() {
        book.process(1, 7, BUY, LIMIT, GTC, false, 100, 5, listener); // owner 7 стоит бидом
        MatchResult r = book.process(2, 7, SELL, LIMIT, GTC, false, 100, 5, listener); // owner 7 агрессор
        assertEquals(OrderStatus.CANCELED, r.status());
        assertEquals(RejectReason.SELF_TRADE_PREVENTED, r.rejectReason());
        assertEquals(0, r.filledQuantity());
        assertTrue(trades.isEmpty());
        assertEquals(100, book.bestBid()); // исходный бид цел
    }

    @Test
    void differentOwnersTradeNormally() {
        book.process(1, 7, BUY, LIMIT, GTC, false, 100, 5, listener);
        MatchResult r = book.process(2, 8, SELL, LIMIT, GTC, false, 100, 5, listener);
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(1, trades.size());
    }

    @Test
    void ownerZeroDisablesStp() {
        book.process(1, 0, BUY, LIMIT, GTC, false, 100, 5, listener);
        MatchResult r = book.process(2, 0, SELL, LIMIT, GTC, false, 100, 5, listener);
        assertEquals(OrderStatus.FILLED, r.status());
        assertFalse(trades.isEmpty());
    }

    @Test
    void stpAfterPartialFillCarriesReason() {
        book.process(1, 8, BUY, LIMIT, GTC, false, 100, 5, listener); // чужой бид
        book.process(2, 7, BUY, LIMIT, GTC, false, 100, 5, listener); // свой бид (owner 7) — сзади
        MatchResult r = book.process(3, 7, SELL, LIMIT, GTC, false, 100, 10, listener); // owner 7 агрессор
        assertEquals(OrderStatus.PARTIALLY_FILLED, r.status());
        assertEquals(5, r.filledQuantity());           // исполнил чужой бид
        assertEquals(0, r.leavesQuantity());           // остаток отменён по STP
        assertEquals(RejectReason.SELF_TRADE_PREVENTED, r.rejectReason());
    }

    // --- валидация входа ---

    @Test
    void duplicateLiveOrderIdIsRejected() {
        limit(1, BUY, 100, 5);
        MatchResult r = limit(1, BUY, 100, 5); // тот же id ещё жив
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.DUPLICATE_ORDER_ID, r.rejectReason());
        assertEquals(5, book.bidVolumeAt(100)); // вторая заявка не добавилась
        assertEquals(1, book.openOrders());
    }

    @Test
    void orderIdReusableAfterFill() {
        limit(1, SELL, 100, 5);
        limit(2, BUY, 100, 5);   // id 1 полностью исполнен и удалён из индекса
        MatchResult r = limit(1, BUY, 99, 3); // id 1 снова свободен
        assertEquals(OrderStatus.RESTING, r.status());
    }

    @Test
    void zeroQuantityIsRejected() {
        MatchResult r = limit(1, BUY, 100, 0);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.INVALID_QUANTITY, r.rejectReason());
    }

    @Test
    void negativeQuantityIsRejected() {
        MatchResult r = limit(1, BUY, 100, -5);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.INVALID_QUANTITY, r.rejectReason());
    }

    @Test
    void nonPositiveLimitPriceIsRejected() {
        MatchResult r = limit(1, BUY, 0, 5);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.INVALID_PRICE, r.rejectReason());
    }

    @Test
    void fokFillableNearLongMaxDoesNotOverflow() {
        long huge = Long.MAX_VALUE / 2 + 10;
        book.process(1, 0, SELL, LIMIT, GTC, false, 100, huge, listener);
        book.process(2, 0, SELL, LIMIT, GTC, false, 101, huge, listener);
        // потребность меньше суммарной ликвидности, но их сумма переполняет long
        MatchResult r = book.process(3, 0, BUY, LIMIT, FOK, false, 101, Long.MAX_VALUE / 2 + 15, listener);
        assertEquals(OrderStatus.FILLED, r.status());
    }
}
