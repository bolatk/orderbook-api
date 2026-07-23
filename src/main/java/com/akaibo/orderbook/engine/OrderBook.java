package com.akaibo.orderbook.engine;

import org.agrona.collections.Long2ObjectHashMap;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.TreeMap;

/**
 * Лимитный стакан одного инструмента с приоритетом «цена — время» (price-time
 * priority) и поддержкой рыночных заявок, time-in-force (GTC/IOC/FOK),
 * POST_ONLY, отмены по {@code orderId} и защиты от самоторговли (STP).
 *
 * <p>Заявки на покупку хранятся в {@link TreeMap} по убыванию цены, на продажу —
 * по возрастанию; каждый ценовой уровень — FIFO-очередь ({@link ArrayDeque}).
 * Индекс {@code ordersById} даёт отмену за O(1): заявка помечается «надгробием»
 * и лениво выбрасывается из очереди при матчинге.
 *
 * <p>Класс <b>не потокобезопасен</b> и рассчитан на принцип единственного писателя
 * (single-writer): его крутит один поток матчинг-движка.
 */
public final class OrderBook {

    private static final long NO_PRICE = -1;

    private final TreeMap<Long, ArrayDeque<Order>> bids = new TreeMap<>((a, b) -> Long.compare(b, a));
    private final TreeMap<Long, ArrayDeque<Order>> asks = new TreeMap<>();
    // Примитивные long-ключи без боксинга: индекс живых заявок для отмены за O(1).
    private final Long2ObjectHashMap<Order> ordersById = new Long2ObjectHashMap<>();

    private final MatchResult result = new MatchResult();

    /**
     * Обрабатывает входящую заявку.
     *
     * @param ownerId  идентификатор владельца для STP; {@code 0} отключает STP
     * @param postOnly для LIMIT: заявка обязана только добавлять ликвидность
     * @param listener колбэк на каждую сделку (может быть {@code null})
     * @return переиспользуемый {@link MatchResult}; валиден до следующего вызова
     */
    public MatchResult process(final long orderId, final int ownerId, final Side side,
                               final OrderType type, final TimeInForce tif, final boolean postOnly,
                               final long price, final long quantity, final TradeListener listener) {
        result.reset();

        // Валидация входа до любых побочных эффектов
        if (quantity <= 0) {
            result.reject(RejectReason.INVALID_QUANTITY);
            return result;
        }
        if (type == OrderType.LIMIT && price <= 0) {
            result.reject(RejectReason.INVALID_PRICE);
            return result;
        }
        if (ordersById.containsKey(orderId)) {
            result.reject(RejectReason.DUPLICATE_ORDER_ID); // защита от «призрачной» заявки
            return result;
        }

        final TreeMap<Long, ArrayDeque<Order>> opposite = side == Side.BUY ? asks : bids;

        if (type == OrderType.LIMIT && postOnly && wouldCross(side, price, opposite)) {
            result.reject(RejectReason.POST_ONLY_WOULD_CROSS);
            return result;
        }
        if (tif == TimeInForce.FOK && !isFillable(side, type, price, quantity, ownerId)) {
            result.reject(RejectReason.FOK_NOT_FILLABLE);
            return result;
        }

        long remaining = quantity;
        boolean selfTradeStop = false;

        matching:
        while (remaining > 0 && !opposite.isEmpty()) {
            final Map.Entry<Long, ArrayDeque<Order>> best = opposite.firstEntry();
            final long bestPrice = best.getKey();
            if (type == OrderType.LIMIT && !crosses(side, price, bestPrice)) {
                break; // лучшая встречная цена хуже лимита
            }
            final ArrayDeque<Order> level = best.getValue();
            while (remaining > 0 && !level.isEmpty()) {
                final Order maker = level.peekFirst();
                if (maker.isCanceled()) {
                    level.pollFirst(); // ленивое удаление надгробия
                    continue;
                }
                if (stpApplies(ownerId, maker.ownerId())) {
                    selfTradeStop = true;
                    break matching; // STP: агрессор не торгует против своей заявки
                }
                final long tradeQty = Math.min(remaining, maker.remainingQuantity());
                maker.reduce(tradeQty);
                remaining -= tradeQty;
                result.recordTrade(bestPrice, tradeQty);
                if (listener != null) {
                    listener.onTrade(orderId, maker.orderId(), bestPrice, tradeQty);
                }
                if (maker.isFilled()) {
                    level.pollFirst();
                    ordersById.remove(maker.orderId());
                }
            }
            if (level.isEmpty()) {
                opposite.pollFirstEntry();
            }
        }

        final long filled = quantity - remaining;
        final boolean canRest = type == OrderType.LIMIT && tif == TimeInForce.GTC
            && !selfTradeStop && remaining > 0;

        if (canRest) {
            final Order resting = new Order(orderId, ownerId, side, price, remaining);
            rest(resting, side);
            ordersById.put(orderId, resting);
            result.finalise(filled > 0 ? OrderStatus.PARTIALLY_FILLED : OrderStatus.RESTING, remaining);
        } else if (remaining == 0) {
            result.finalise(OrderStatus.FILLED, 0);
        } else if (filled > 0) {
            result.finalise(OrderStatus.PARTIALLY_FILLED, 0); // остаток IOC/MARKET/STP отменён
            if (selfTradeStop) {
                result.setRejectReason(RejectReason.SELF_TRADE_PREVENTED);
            }
        } else {
            final RejectReason reason = selfTradeStop ? RejectReason.SELF_TRADE_PREVENTED
                : (type == OrderType.MARKET ? RejectReason.NO_LIQUIDITY : RejectReason.NONE);
            result.cancel(reason, 0);
        }
        return result;
    }

    /**
     * Отменяет стоящую заявку по идентификатору.
     *
     * @return {@link OrderStatus#CANCELED} с остатком в {@code leavesQuantity},
     *         либо {@link OrderStatus#REJECTED}/{@link RejectReason#UNKNOWN_ORDER},
     *         если заявка не найдена.
     */
    public MatchResult cancel(final long orderId) {
        result.reset();
        final Order order = ordersById.remove(orderId);
        if (order == null) {
            result.reject(RejectReason.UNKNOWN_ORDER);
            return result;
        }
        final long leaves = order.remainingQuantity();
        order.cancel();
        result.cancel(RejectReason.NONE, leaves);
        return result;
    }

    private void rest(final Order order, final Side side) {
        final TreeMap<Long, ArrayDeque<Order>> book = side == Side.BUY ? bids : asks;
        book.computeIfAbsent(order.price(), p -> new ArrayDeque<>()).addLast(order);
    }

    /**
     * Можно ли немедленно исполнить {@code need} для агрессора — с учётом лимитной
     * цены, отменённых надгробий и STP (обход обрывается на первой встречной заявке
     * того же владельца, как и матчинг). Проверка для FOK. Считает без сложения
     * объёмов (вычитает из потребности), чтобы исключить переполнение {@code long}.
     */
    private boolean isFillable(final Side side, final OrderType type, final long price,
                               final long need, final int ownerId) {
        final TreeMap<Long, ArrayDeque<Order>> opposite = side == Side.BUY ? asks : bids;
        long remainingNeed = need;
        for (final Map.Entry<Long, ArrayDeque<Order>> e : opposite.entrySet()) {
            if (type == OrderType.LIMIT && !crosses(side, price, e.getKey())) {
                break;
            }
            for (final Order maker : e.getValue()) {
                if (maker.isCanceled()) {
                    continue;
                }
                if (stpApplies(ownerId, maker.ownerId())) {
                    return false; // остановились на своей заявке раньше, чем набрали объём
                }
                if (maker.remainingQuantity() >= remainingNeed) {
                    return true;
                }
                remainingNeed -= maker.remainingQuantity();
            }
        }
        return false;
    }

    private boolean wouldCross(final Side side, final long price,
                               final TreeMap<Long, ArrayDeque<Order>> opposite) {
        final long best = bestLivePrice(opposite);
        return best != NO_PRICE && crosses(side, price, best);
    }

    private static boolean crosses(final Side aggressor, final long limitPrice, final long bookPrice) {
        return aggressor == Side.BUY ? limitPrice >= bookPrice : limitPrice <= bookPrice;
    }

    private static boolean stpApplies(final int takerOwner, final int makerOwner) {
        return takerOwner != 0 && takerOwner == makerOwner;
    }

    /** Лучшая цена стороны с живой (не отменённой) заявкой или {@link #NO_PRICE}. */
    private static long bestLivePrice(final TreeMap<Long, ArrayDeque<Order>> book) {
        for (final Map.Entry<Long, ArrayDeque<Order>> e : book.entrySet()) {
            for (final Order o : e.getValue()) {
                if (!o.isCanceled()) {
                    return e.getKey();
                }
            }
        }
        return NO_PRICE;
    }

    public long bestBid() {
        return bestLivePrice(bids);
    }

    public long bestAsk() {
        return bestLivePrice(asks);
    }

    public long bidVolumeAt(final long price) {
        return volumeAt(bids, price);
    }

    public long askVolumeAt(final long price) {
        return volumeAt(asks, price);
    }

    private static long volumeAt(final TreeMap<Long, ArrayDeque<Order>> book, final long price) {
        final ArrayDeque<Order> level = book.get(price);
        if (level == null) {
            return 0;
        }
        long total = 0;
        for (final Order o : level) {
            total += o.remainingQuantity(); // отменённые дают 0
        }
        return total;
    }

    public int bidLevels() {
        return bids.size();
    }

    public int askLevels() {
        return asks.size();
    }

    /** Число заявок в индексе (живых, стоящих в стакане). */
    public int openOrders() {
        return ordersById.size();
    }
}
