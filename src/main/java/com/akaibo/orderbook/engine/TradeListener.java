package com.akaibo.orderbook.engine;

/**
 * Колбэк, вызываемый матчинг-движком на каждую сделку. Используется вместо
 * возврата коллекции сделок, чтобы не аллоцировать объекты в горячем цикле.
 */
@FunctionalInterface
public interface TradeListener {
    /**
     * @param takerOrderId  идентификатор агрессивной заявки (входящей)
     * @param makerOrderId  идентификатор пассивной заявки (стоявшей в стакане)
     * @param price         цена сделки в тиках (всегда цена мейкера)
     * @param quantity      объём сделки
     */
    void onTrade(long takerOrderId, long makerOrderId, long price, long quantity);
}
