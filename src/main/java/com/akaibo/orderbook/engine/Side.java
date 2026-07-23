package com.akaibo.orderbook.engine;

/**
 * Сторона заявки. Значения кодируются одним байтом в бинарном протоколе
 * ({@link com.akaibo.orderbook.message.OrderCodec}).
 */
public enum Side {
    BUY,
    SELL;

    private static final Side[] VALUES = values();

    public static Side of(final byte code) {
        return VALUES[code];
    }

    public byte code() {
        return (byte) ordinal();
    }

    public Side opposite() {
        return this == BUY ? SELL : BUY;
    }
}
