package com.akaibo.orderbook.engine;

/**
 * Тип заявки. Кодируется одним байтом в протоколе
 * ({@link com.akaibo.orderbook.message.OrderCodec}).
 */
public enum OrderType {
    /** Лимитная: исполняется по цене не хуже указанной, остаток может встать в стакан. */
    LIMIT,
    /** Рыночная: исполняется по любым встречным ценам, в стакан не ставится. */
    MARKET;

    private static final OrderType[] VALUES = values();

    public static OrderType of(final byte code) {
        return VALUES[code];
    }

    public byte code() {
        return (byte) ordinal();
    }
}
