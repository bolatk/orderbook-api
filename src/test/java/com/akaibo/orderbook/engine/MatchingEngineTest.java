package com.akaibo.orderbook.engine;

import org.junit.jupiter.api.Test;

import static com.akaibo.orderbook.engine.OrderType.LIMIT;
import static com.akaibo.orderbook.engine.Side.BUY;
import static com.akaibo.orderbook.engine.Side.SELL;
import static com.akaibo.orderbook.engine.TimeInForce.GTC;
import static org.junit.jupiter.api.Assertions.assertEquals;

class MatchingEngineTest {

    private final MatchingEngine engine = new MatchingEngine();

    private MatchResult limit(int symbol, long id, Side side, long price, long qty) {
        return engine.process(symbol, id, 0, side, LIMIT, GTC, false, price, qty, null);
    }

    @Test
    void booksAreIsolatedPerSymbol() {
        limit(1, 10, SELL, 100, 5);
        limit(2, 20, SELL, 200, 5);
        assertEquals(2, engine.symbolCount());

        // Заявка на инструмент 1 не трогает инструмент 2
        MatchResult r = limit(1, 11, BUY, 100, 5);
        assertEquals(OrderStatus.FILLED, r.status());
        assertEquals(200, engine.book(2).bestAsk());
        assertEquals(5, engine.book(2).askVolumeAt(200));
        assertEquals(-1, engine.book(1).bestAsk());
    }

    @Test
    void sameOrderIdInDifferentBooksIsIndependent() {
        limit(1, 100, BUY, 50, 3);
        limit(2, 100, BUY, 60, 4);
        assertEquals(50, engine.book(1).bestBid());
        assertEquals(60, engine.book(2).bestBid());

        MatchResult r = engine.cancel(1, 100);
        assertEquals(OrderStatus.CANCELED, r.status());
        assertEquals(-1, engine.book(1).bestBid());
        assertEquals(60, engine.book(2).bestBid()); // другой стакан не затронут
    }

    @Test
    void cancelOnUnknownSymbolIsRejected() {
        MatchResult r = engine.cancel(999, 1);
        assertEquals(OrderStatus.REJECTED, r.status());
        assertEquals(RejectReason.UNKNOWN_ORDER, r.rejectReason());
    }
}
