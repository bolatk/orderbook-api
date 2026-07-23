package com.akaibo.orderbook.bench;

import com.akaibo.orderbook.message.OrderCodec;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.HdrHistogram.Histogram;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.BusySpinIdleStrategy;

/**
 * Читает отчёты об исполнении из egress-подписки на собственном потоке и, когда
 * включён режим записи, фиксирует end-to-end задержку (round-trip) в
 * {@link Histogram}.
 *
 * <p>Задержка = {@code System.nanoTime()} в момент получения − момент отправки,
 * зашитый в заявку. Запись ведётся через {@code recordValueWithExpectedInterval}
 * для коррекции coordinated omission при фиксированном целевом темпе.
 *
 * <p>Гистограмму читает поток бенчмарка только после {@link Thread#join()} — это
 * даёт корректный happens-before без дополнительной синхронизации.
 */
final class EgressConsumer implements Runnable {

    private final Subscription egress;
    private final FragmentHandler fragmentHandler = this::onReport;
    private final Histogram histogram = new Histogram(1, 60_000_000_000L, 3);

    private volatile boolean running = true;
    private volatile boolean recording = false;
    private volatile long expectedIntervalNanos = 0;
    private volatile long received = 0;

    EgressConsumer(final Subscription egress) {
        this.egress = egress;
    }

    @Override
    public void run() {
        final BusySpinIdleStrategy idle = new BusySpinIdleStrategy();
        while (running) {
            final int fragments = egress.poll(fragmentHandler, 32);
            idle.idle(fragments);
        }
    }

    private void onReport(final DirectBuffer buffer, final int offset, final int length, final Header header) {
        if (OrderCodec.msgType(buffer, offset) != OrderCodec.MSG_REPORT) {
            return;
        }
        if (recording) {
            final long rtt = System.nanoTime() - OrderCodec.originTimestamp(buffer, offset);
            if (rtt > 0) {
                if (expectedIntervalNanos > 0) {
                    histogram.recordValueWithExpectedInterval(rtt, expectedIntervalNanos);
                } else {
                    histogram.recordValue(rtt);
                }
            }
        }
        received++;
    }

    void startRecording(final long expectedIntervalNanos) {
        this.expectedIntervalNanos = expectedIntervalNanos;
        this.histogram.reset();
        this.recording = true;
    }

    void stopRecording() {
        this.recording = false;
    }

    /** Монотонный счётчик полученных отчётов; пишется только потоком-консьюмером. */
    long received() {
        return received;
    }

    void stop() {
        this.running = false;
    }

    /** Копия гистограммы; безопасно вызывать после остановки записи. */
    Histogram histogramCopy() {
        return histogram.copy();
    }
}
