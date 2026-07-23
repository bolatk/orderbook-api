package com.akaibo.orderbook.engine;

/**
 * Время жизни заявки (time-in-force). Кодируется одним байтом.
 */
public enum TimeInForce {
    /** Good-Til-Cancelled: остаток стоит в стакане до отмены. */
    GTC,
    /** Immediate-Or-Cancel: матчится сразу, неисполненный остаток отменяется. */
    IOC,
    /** Fill-Or-Kill: либо исполняется целиком немедленно, либо отклоняется полностью. */
    FOK;

    private static final TimeInForce[] VALUES = values();

    public static TimeInForce of(final byte code) {
        return VALUES[code];
    }

    public byte code() {
        return (byte) ordinal();
    }
}
