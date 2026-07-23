package com.akaibo.orderbook.engine;

/**
 * Изменяемый результат обработки одной заявки или команды отмены.
 * Переиспользуется между вызовами {@link OrderBook}, чтобы не создавать мусор на
 * горячем пути: результат валиден только до следующего вызова.
 */
public final class MatchResult {

    private OrderStatus status;
    private RejectReason rejectReason;
    private long filledQuantity;
    private long leavesQuantity;
    private long tradeCount;
    private long lastTradePrice;

    void reset() {
        status = OrderStatus.RESTING;
        rejectReason = RejectReason.NONE;
        filledQuantity = 0;
        leavesQuantity = 0;
        tradeCount = 0;
        lastTradePrice = 0;
    }

    void recordTrade(final long price, final long quantity) {
        filledQuantity += quantity;
        tradeCount++;
        lastTradePrice = price;
    }

    void reject(final RejectReason reason) {
        status = OrderStatus.REJECTED;
        rejectReason = reason;
    }

    void finalise(final OrderStatus status, final long leavesQuantity) {
        this.status = status;
        this.leavesQuantity = leavesQuantity;
    }

    void setRejectReason(final RejectReason reason) {
        this.rejectReason = reason;
    }

    void cancel(final RejectReason reason, final long leavesQuantity) {
        this.status = OrderStatus.CANCELED;
        this.rejectReason = reason;
        this.leavesQuantity = leavesQuantity;
    }

    public OrderStatus status() {
        return status;
    }

    public RejectReason rejectReason() {
        return rejectReason;
    }

    public long filledQuantity() {
        return filledQuantity;
    }

    public long leavesQuantity() {
        return leavesQuantity;
    }

    public long tradeCount() {
        return tradeCount;
    }

    public long lastTradePrice() {
        return lastTradePrice;
    }
}
