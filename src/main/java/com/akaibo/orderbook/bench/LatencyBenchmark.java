package com.akaibo.orderbook.bench;

import com.akaibo.orderbook.aeron.AeronConfig;
import com.akaibo.orderbook.aeron.MatchingEngineService;
import com.akaibo.orderbook.engine.OrderType;
import com.akaibo.orderbook.engine.Side;
import com.akaibo.orderbook.engine.TimeInForce;
import com.akaibo.orderbook.message.OrderCodec;
import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramIterationValue;
import org.agrona.BufferUtil;
import org.agrona.CloseHelper;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.locks.LockSupport;

/**
 * Нагрузочный бенчмарк матчинг-движка поверх Aeron. Поднимает встроенный
 * media driver, соединяет шлюз-издатель, матчинг-движок и консьюмера отчётов
 * через каналы Aeron (IPC или UDP), после чего прогоняет три фазы:
 *
 * <ol>
 *   <li><b>Warmup</b> — прогрев JIT и заполнение стакана, без записи метрик;</li>
 *   <li><b>Latency</b> — отправка с фиксированным темпом (coordinated-omission-safe),
 *       запись round-trip задержки в HdrHistogram;</li>
 *   <li><b>Throughput</b> — насыщение канала, замер сквозной пропускной способности.</li>
 * </ol>
 *
 * Результаты печатаются в консоль и сохраняются в {@code target/benchmark/results-<label>.json}.
 *
 * <p>Параметры задаются системными свойствами (-D...): {@code orderbook.transport}
 * (ipc|udp), {@code orderbook.warmup}, {@code orderbook.latency.messages},
 * {@code orderbook.latency.rate}, {@code orderbook.throughput.messages}.
 */
public final class LatencyBenchmark {

    private static final int MID_PRICE = 10_000;
    private static final long AWAIT_TIMEOUT_NANOS = 120_000_000_000L; // 120 c

    private final AeronConfig config;
    private final int warmupMessages;
    private final int latencyMessages;
    private final int latencyRate;
    private final int throughputMessages;

    private LatencyBenchmark(final AeronConfig config, final int warmupMessages, final int latencyMessages,
                             final int latencyRate, final int throughputMessages) {
        this.config = config;
        this.warmupMessages = warmupMessages;
        this.latencyMessages = latencyMessages;
        this.latencyRate = latencyRate;
        this.throughputMessages = throughputMessages;
    }

    public static void main(final String[] args) throws Exception {
        final String transport = args.length > 0 ? args[0] : System.getProperty("orderbook.transport", "ipc");
        final int basePort = Integer.getInteger("orderbook.udp.basePort", 40123);
        final AeronConfig config = AeronConfig.fromSpec(transport, basePort);

        final int warmup = Integer.getInteger("orderbook.warmup", 200_000);
        final int latencyMessages = Integer.getInteger("orderbook.latency.messages", 300_000);
        final int latencyRate = Integer.getInteger("orderbook.latency.rate", 50_000);
        final int throughputMessages = Integer.getInteger("orderbook.throughput.messages", 1_000_000);

        new LatencyBenchmark(config, warmup, latencyMessages, latencyRate, throughputMessages).run();
    }

    private void run() throws Exception {
        System.out.printf("=== Aeron orderbook benchmark: транспорт=%s ===%n", config.label());
        System.out.printf("ingress=%s (stream %d), egress=%s (stream %d)%n",
            config.ingressChannel(), config.ingressStreamId(), config.egressChannel(), config.egressStreamId());

        final MediaDriver.Context driverCtx = new MediaDriver.Context()
            .threadingMode(ThreadingMode.SHARED)
            .dirDeleteOnStart(true)
            .dirDeleteOnShutdown(true);

        try (MediaDriver driver = MediaDriver.launchEmbedded(driverCtx);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {

            final ExclusivePublication ingressPub =
                aeron.addExclusivePublication(config.ingressChannel(), config.ingressStreamId());
            final Subscription ingressSub =
                aeron.addSubscription(config.ingressChannel(), config.ingressStreamId());
            final ExclusivePublication egressPub =
                aeron.addExclusivePublication(config.egressChannel(), config.egressStreamId());
            final Subscription egressSub =
                aeron.addSubscription(config.egressChannel(), config.egressStreamId());

            final MatchingEngineService engine = new MatchingEngineService(ingressSub, egressPub);
            final AgentRunner engineRunner = new AgentRunner(
                new BusySpinIdleStrategy(), Throwable::printStackTrace, null, engine);
            final EgressConsumer consumer = new EgressConsumer(egressSub);
            final Thread consumerThread = new Thread(consumer, "egress-consumer");

            AgentRunner.startOnThread(engineRunner);
            consumerThread.start();

            try {
                awaitConnected(ingressPub, egressPub, ingressSub, egressSub);
                System.out.println("Каналы соединены, старт прогрева...");

                final JsonObject results = new JsonObject()
                    .put("transport", config.label())
                    .put("ingressChannel", config.ingressChannel())
                    .put("egressChannel", config.egressChannel())
                    .put("messageBytes", OrderCodec.MESSAGE_LENGTH)
                    .put("jvm", System.getProperty("java.version"))
                    .put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
                    .put("cores", Runtime.getRuntime().availableProcessors());

                long sent = 0;
                send(ingressPub, sent, warmupMessages, 0, "warmup");
                awaitReceived(consumer, sent + warmupMessages);
                sent += warmupMessages;
                // Пауза: даём асинхронной JIT-компиляции и GC устаканиться до замеров,
                // иначе их паузы попадут в latency-фазу и раздуют хвост из-за CO-коррекции.
                LockSupport.parkNanos(1_000_000_000L);

                // --- Latency ---
                final long intervalNanos = Math.round(1_000_000_000.0 / latencyRate);
                consumer.startRecording(intervalNanos);
                System.out.printf("Latency-фаза: %,d сообщений @ %,d msg/s...%n", latencyMessages, latencyRate);
                send(ingressPub, sent, latencyMessages, latencyRate, "latency");
                awaitReceived(consumer, sent + latencyMessages);
                sent += latencyMessages;
                consumer.stopRecording();
                final Histogram histogram = consumer.histogramCopy();
                results.put("latency", latencyJson(histogram));
                results.put("latencyDistribution", distributionJson(histogram));

                // --- Throughput ---
                System.out.printf("Throughput-фаза: %,d сообщений без ограничения темпа...%n", throughputMessages);
                final long throughputStart = send(ingressPub, sent, throughputMessages, 0, "throughput");
                awaitReceived(consumer, sent + throughputMessages);
                final long throughputEnd = System.nanoTime();
                sent += throughputMessages;
                results.put("throughput", throughputJson(throughputStart, throughputEnd));

                results.put("engine", new JsonObject()
                    .put("processedOrders", engine.processedOrders())
                    .put("publishFailures", engine.publishFailures())
                    .put("bidLevels", engine.engine().book(0).bidLevels())
                    .put("askLevels", engine.engine().book(0).askLevels())
                    .put("bestBid", engine.engine().book(0).bestBid())
                    .put("bestAsk", engine.engine().book(0).bestAsk()));

                printSummary(results, histogram);
                writeResults(results);
            } finally {
                consumer.stop();
                consumerThread.join(5_000);
                CloseHelper.quietClose(engineRunner);
            }
        }
    }

    /**
     * Отправляет {@code count} заявок и возвращает момент отправки первой (nanoTime).
     * Если {@code rate>0} — с постоянным интервалом относительно единой временной базы
     * (защита от coordinated omission); иначе — без пауз, на максимальной скорости.
     * Ожидание доставки отчётов делает вызывающий код.
     */
    private long send(final ExclusivePublication pub, final long alreadySent,
                      final int count, final int rate, final String label) {
        final UnsafeBuffer buffer =
            new UnsafeBuffer(BufferUtil.allocateDirectAligned(OrderCodec.MESSAGE_LENGTH, 64));
        final Random random = new Random(42 + label.hashCode());
        final long intervalNanos = rate > 0 ? Math.round(1_000_000_000.0 / rate) : 0;
        final long start = System.nanoTime();
        long first = start;

        for (int i = 0; i < count; i++) {
            if (intervalNanos > 0) {
                final long intended = start + i * intervalNanos;
                while (System.nanoTime() < intended) {
                    Thread.onSpinWait();
                }
            }
            final long orderId = alreadySent + i + 1;
            final Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            final long price = MID_PRICE + random.nextInt(21) - 10;
            final long quantity = 1 + random.nextInt(10);
            final long origin = System.nanoTime();
            if (i == 0) {
                first = origin;
            }
            // Профиль замера — обычные лимитные GTC-заявки одного инструмента
            // (symbolId=0, ownerId=0 → STP выключен), чтобы числа были сопоставимы между прогонами.
            OrderCodec.encodeNewOrder(buffer, 0, orderId, 0, 0, side.code(),
                OrderType.LIMIT.code(), TimeInForce.GTC.code(), (byte) 0, price, quantity, origin);
            offer(pub, buffer);
        }
        return first;
    }

    private void offer(final ExclusivePublication pub, final UnsafeBuffer buffer) {
        long result;
        while ((result = pub.offer(buffer, 0, OrderCodec.MESSAGE_LENGTH)) < 0) {
            if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED) {
                throw new IllegalStateException("Публикация недоступна: " + result);
            }
            Thread.onSpinWait();
        }
    }

    private void awaitReceived(final EgressConsumer consumer, final long target) {
        final long deadline = System.nanoTime() + AWAIT_TIMEOUT_NANOS;
        while (consumer.received() < target) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                    "Таймаут ожидания отчётов: получено " + consumer.received() + " из " + target);
            }
            Thread.onSpinWait();
        }
    }

    private void awaitConnected(final Publication a, final Publication b,
                                final Subscription c, final Subscription d) {
        final long deadline = System.nanoTime() + 10_000_000_000L;
        while (!(a.isConnected() && b.isConnected() && c.isConnected() && d.isConnected())) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Каналы Aeron не соединились за отведённое время");
            }
            Thread.onSpinWait();
        }
    }

    private static JsonObject latencyJson(final Histogram h) {
        return new JsonObject()
            .put("unit", "nanoseconds")
            .put("count", h.getTotalCount())
            .put("min", h.getMinValue())
            .put("mean", Math.round(h.getMean()))
            .put("p50", h.getValueAtPercentile(50.0))
            .put("p90", h.getValueAtPercentile(90.0))
            .put("p99", h.getValueAtPercentile(99.0))
            .put("p999", h.getValueAtPercentile(99.9))
            .put("p9999", h.getValueAtPercentile(99.99))
            .put("max", h.getMaxValue());
    }

    private static JsonArray distributionJson(final Histogram h) {
        final JsonArray points = new JsonArray();
        for (final HistogramIterationValue v : h.percentiles(5)) {
            points.add(new JsonObject()
                .put("percentile", v.getPercentileLevelIteratedTo())
                .put("valueNanos", v.getValueIteratedTo()));
        }
        return points;
    }

    private JsonObject throughputJson(final long startNanos, final long endNanos) {
        final double seconds = (endNanos - startNanos) / 1_000_000_000.0;
        final double msgsPerSec = throughputMessages / seconds;
        return new JsonObject()
            .put("messages", throughputMessages)
            .put("elapsedSeconds", round(seconds, 4))
            .put("messagesPerSecond", Math.round(msgsPerSec))
            .put("megabytesPerSecond", round(msgsPerSec * OrderCodec.MESSAGE_LENGTH / 1_000_000.0, 2));
    }

    private void printSummary(final JsonObject results, final Histogram h) {
        System.out.println();
        System.out.println("================ РЕЗУЛЬТАТЫ (" + config.label() + ") ================");
        System.out.printf("Latency round-trip (мкс): p50=%.1f  p90=%.1f  p99=%.1f  p99.9=%.1f  max=%.1f%n",
            us(h.getValueAtPercentile(50)), us(h.getValueAtPercentile(90)),
            us(h.getValueAtPercentile(99)), us(h.getValueAtPercentile(99.9)), us(h.getMaxValue()));
        final JsonObject t = results.getJsonObject("throughput");
        System.out.printf("Throughput: %,d msg/s  (%.1f МБ/с) за %.2f c%n",
            t.getLong("messagesPerSecond"), t.getDouble("megabytesPerSecond"), t.getDouble("elapsedSeconds"));
        final JsonObject e = results.getJsonObject("engine");
        System.out.printf("Движок: обработано=%,d  publishFailures=%d  уровней bid/ask=%d/%d%n",
            e.getLong("processedOrders"), e.getLong("publishFailures"),
            e.getInteger("bidLevels"), e.getInteger("askLevels"));
        System.out.println("=================================================");
    }

    private void writeResults(final JsonObject results) throws Exception {
        final Path dir = Path.of("target", "benchmark");
        Files.createDirectories(dir);
        final Path file = dir.resolve("results-" + config.label().toLowerCase() + ".json");
        Files.writeString(file, results.encodePrettily());
        System.out.println("Результаты сохранены: " + file.toAbsolutePath());
    }

    private static double us(final double nanos) {
        return nanos / 1_000.0;
    }

    private static double round(final double value, final int places) {
        final double factor = Math.pow(10, places);
        return Math.round(value * factor) / factor;
    }
}
