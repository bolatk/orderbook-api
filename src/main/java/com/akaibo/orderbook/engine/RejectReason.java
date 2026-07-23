package com.akaibo.orderbook.engine;

/**
 * Причина отклонения ({@link OrderStatus#REJECTED}) или отмены заявки.
 * Код (ordinal) передаётся байтом в отчёте.
 */
public enum RejectReason {
    /** Причины нет (заявка принята). */
    NONE,
    /** POST_ONLY-заявка сразу скроссила бы стакан — забирала бы ликвидность. */
    POST_ONLY_WOULD_CROSS,
    /** FOK-заявку нельзя исполнить целиком по доступной ликвидности. */
    FOK_NOT_FILLABLE,
    /** Рыночная заявка не нашла встречной ликвидности. */
    NO_LIQUIDITY,
    /** Отмена сослалась на неизвестный orderId. */
    UNKNOWN_ORDER,
    /** Сработала защита от самоторговли (self-trade prevention). */
    SELF_TRADE_PREVENTED,
    /** Заявка с уже занятым (живым) orderId. */
    DUPLICATE_ORDER_ID,
    /** Некорректный объём (quantity ≤ 0). */
    INVALID_QUANTITY,
    /** Некорректная цена лимитной заявки (price ≤ 0). */
    INVALID_PRICE,
    /** Битое или неполное сообщение (длина/коды полей вне допустимого). */
    MALFORMED;

    private static final RejectReason[] VALUES = values();

    public static RejectReason of(final byte code) {
        return VALUES[code];
    }

    public byte code() {
        return (byte) ordinal();
    }
}
