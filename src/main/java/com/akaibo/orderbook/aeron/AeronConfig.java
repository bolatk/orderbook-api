package com.akaibo.orderbook.aeron;

/**
 * Конфигурация каналов Aeron для пары «шлюз → движок» (ingress) и
 * «движок → шлюз» (egress).
 *
 * <p>Для IPC оба потока идут по одному каналу {@code aeron:ipc} и различаются
 * только stream id. Для UDP используются два эндпоинта на соседних портах, чтобы
 * ingress и egress не пересекались.
 */
public record AeronConfig(
    String label,
    String ingressChannel,
    int ingressStreamId,
    String egressChannel,
    int egressStreamId
) {
    public static final int INGRESS_STREAM_ID = 10;
    public static final int EGRESS_STREAM_ID = 20;

    /**
     * Строит конфигурацию по короткой спецификации:
     * <ul>
     *   <li>{@code ipc} — разделяемая память (минимальная задержка);</li>
     *   <li>{@code udp} — UDP-петля localhost на портах {@code basePort} / {@code basePort+1}.</li>
     * </ul>
     */
    public static AeronConfig fromSpec(final String spec, final int basePort) {
        final String s = spec == null ? "ipc" : spec.trim().toLowerCase();
        if (s.equals("ipc")) {
            return new AeronConfig("IPC", "aeron:ipc", INGRESS_STREAM_ID, "aeron:ipc", EGRESS_STREAM_ID);
        }
        if (s.equals("udp")) {
            final String ingress = "aeron:udp?endpoint=localhost:" + basePort;
            final String egress = "aeron:udp?endpoint=localhost:" + (basePort + 1);
            return new AeronConfig("UDP", ingress, INGRESS_STREAM_ID, egress, EGRESS_STREAM_ID);
        }
        throw new IllegalArgumentException("Неизвестный транспорт: " + spec + " (ожидается ipc|udp)");
    }
}
