package com.akaibo.orderbook.engine;

/**
 * Итоговый статус обработки заявки или команды отмены. Код (ordinal) передаётся
 * байтом в отчёте об исполнении.
 */
public enum OrderStatus {
    /** Ничего не исполнилось, заявка целиком встала в стакан. */
    RESTING,
    /** Часть исполнена; остаток либо стоит в стакане (GTC), либо отменён (IOC/MARKET). */
    PARTIALLY_FILLED,
    /** Исполнена полностью. */
    FILLED,
    /** Отменена: остаток IOC/MARKET, self-trade, либо команда cancel. */
    CANCELED,
    /** Отклонена до постановки в стакан (POST_ONLY/FOK/неизвестная отмена). */
    REJECTED;

    private static final OrderStatus[] VALUES = values();

    public static OrderStatus of(final byte code) {
        return VALUES[code];
    }

    public byte code() {
        return (byte) ordinal();
    }
}
