package com.akaibo.orderbook.engine;

/**
 * Лимитная заявка, стоящая в стакане. Поле {@code remainingQuantity} изменяемое —
 * оно уменьшается по мере исполнения заявки встречными агрессорами.
 *
 * <p>Цена хранится в целочисленных тиках (минимальный шаг цены), чтобы полностью
 * исключить арифметику с плавающей точкой в матчинг-движке.
 *
 * <p>Отмена реализована как «надгробие» (tombstone): {@link #cancel()} помечает
 * заявку и обнуляет остаток, а физически из очереди уровня она удаляется лениво —
 * когда до неё дойдёт матчинг. Это даёт отмену за O(1) без обхода очереди.
 */
public final class Order {
    private final long orderId;
    private final int ownerId;
    private final Side side;
    private final long price;
    private long remainingQuantity;
    private boolean canceled;

    public Order(final long orderId, final int ownerId, final Side side,
                 final long price, final long quantity) {
        this.orderId = orderId;
        this.ownerId = ownerId;
        this.side = side;
        this.price = price;
        this.remainingQuantity = quantity;
    }

    public long orderId() {
        return orderId;
    }

    public int ownerId() {
        return ownerId;
    }

    public Side side() {
        return side;
    }

    public long price() {
        return price;
    }

    public long remainingQuantity() {
        return remainingQuantity;
    }

    public boolean isCanceled() {
        return canceled;
    }

    void reduce(final long quantity) {
        remainingQuantity -= quantity;
    }

    void cancel() {
        canceled = true;
        remainingQuantity = 0;
    }

    boolean isFilled() {
        return remainingQuantity <= 0;
    }
}
