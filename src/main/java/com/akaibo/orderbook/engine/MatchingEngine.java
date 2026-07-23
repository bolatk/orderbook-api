package com.akaibo.orderbook.engine;

import org.agrona.collections.Int2ObjectHashMap;

/**
 * Матчинг-движок на несколько инструментов: держит по одному {@link OrderBook}
 * на символ и маршрутизирует заявки/отмены по {@code symbolId}.
 *
 * <p>Стаканы создаются лениво при первом обращении. Как и {@link OrderBook},
 * движок рассчитан на единственный поток-писатель. Ключи — примитивные int без
 * боксинга ({@link Int2ObjectHashMap}).
 */
public final class MatchingEngine {

    private final Int2ObjectHashMap<OrderBook> books = new Int2ObjectHashMap<>();
    private final MatchResult noBook = new MatchResult();

    public MatchResult process(final int symbolId, final long orderId, final int ownerId,
                               final Side side, final OrderType type, final TimeInForce tif,
                               final boolean postOnly, final long price, final long quantity,
                               final TradeListener listener) {
        return book(symbolId).process(orderId, ownerId, side, type, tif, postOnly, price, quantity, listener);
    }

    public MatchResult cancel(final int symbolId, final long orderId) {
        final OrderBook book = books.get(symbolId);
        if (book == null) {
            noBook.reset(); // не создаём стакан на отмену по неизвестному инструменту
            noBook.reject(RejectReason.UNKNOWN_ORDER);
            return noBook;
        }
        return book.cancel(orderId);
    }

    /** Возвращает (создавая при необходимости) стакан инструмента. */
    public OrderBook book(final int symbolId) {
        return books.computeIfAbsent(symbolId, id -> new OrderBook());
    }

    public int symbolCount() {
        return books.size();
    }
}
