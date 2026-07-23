# Архитектура: Aeron Orderbook

Документ описывает низколатентный матчинг-движок лимитного стакана, обменивающийся сообщениями через [Aeron](https://github.com/aeron-io/aeron) (IPC или UDP), и бенчмарк-обвязку для замера задержки и пропускной способности. Java 17, Maven.

## 1. Обзор

Система принимает заявки (лимитные и рыночные) и команды отмены в компактном бинарном формате (56 байт), матчит их в стаканах по приоритету «цена — время» — по одному стакану на инструмент (`symbolId`) — и публикует отчёт об исполнении обратно. Поддерживаются time-in-force GTC/IOC/FOK, флаг POST_ONLY, отмена по `orderId` за O(1) и защита от самоторговли (STP). Транспорт — Aeron: ingress-поток несёт заявки и отмены от шлюза (в бенчмарке его роль играет `LatencyBenchmark`) к движку, egress-поток — отчёты от движка к консьюмеру (`EgressConsumer`). Весь горячий путь спроектирован без аллокаций и без блокировок: off-heap буферы Agrona, переиспользуемый `MatchResult`, один поток-писатель на все стаканы.

```mermaid
flowchart LR
    P["LatencyBenchmark<br/>(шлюз-издатель)<br/>ExclusivePublication"] -->|"NEW_ORDER / CANCEL, 56 байт<br/>ingress: stream 10"| A1["Aeron<br/>ipc / udp"]
    A1 --> E["MatchingEngineService<br/>(Agrona Agent, 1 поток)<br/>MatchingEngine → OrderBook"]
    E -->|"REPORT, 56 байт<br/>egress: stream 20"| A2["Aeron<br/>ipc / udp"]
    A2 --> C["EgressConsumer<br/>(поток egress-consumer)<br/>HdrHistogram RTT"]
```

Классы по слоям:

| Слой | Классы |
|---|---|
| Движок | `engine/MatchingEngine`, `engine/OrderBook`, `engine/Order`, `engine/Side`, `engine/OrderType`, `engine/TimeInForce`, `engine/OrderStatus`, `engine/RejectReason`, `engine/MatchResult`, `engine/TradeListener` |
| Протокол | `message/OrderCodec` |
| Транспорт | `aeron/AeronConfig`, `aeron/MatchingEngineService` |
| Бенчмарк | `bench/LatencyBenchmark`, `bench/EgressConsumer` |

## 2. Матчинг-движок

### Структура данных

`OrderBook` — стакан одного инструмента — хранит две стороны и индекс живых заявок:

```java
// Покупки: по убыванию цены — лучшая (максимальная) цена первой
private final TreeMap<Long, ArrayDeque<Order>> bids = new TreeMap<>((a, b) -> Long.compare(b, a));
// Продажи: по возрастанию — лучшая (минимальная) цена первой
private final TreeMap<Long, ArrayDeque<Order>> asks = new TreeMap<>();
// Примитивные long-ключи без боксинга: индекс живых заявок для отмены за O(1)
private final Long2ObjectHashMap<Order> ordersById = new Long2ObjectHashMap<>();
```

Ключ `TreeMap` — цена в целочисленных **тиках** (минимальный шаг цены): арифметика с плавающей точкой полностью исключена из движка. Значение — `ArrayDeque<Order>`, FIFO-очередь заявок одного ценового уровня. Порядок в `TreeMap` даёт приоритет по цене, FIFO внутри уровня — приоритет по времени (price-time priority). `ordersById` — `Long2ObjectHashMap` из Agrona с примитивными `long`-ключами (без боксинга): по нему отмена находит заявку за O(1).

`Order` — заявка с идентификатором владельца `ownerId` (для STP) и изменяемым полем `remainingQuantity`, которое уменьшается методом `reduce()` по мере исполнения; `isFilled()` — признак полного исполнения, `isCanceled()` — признак отмены (см. ниже).

### Типы заявок, time-in-force и статусы

Поведение заявки задают три перечисления (все кодируются одним байтом в протоколе):

| Перечисление | Значения | Смысл |
|---|---|---|
| `OrderType` | `LIMIT`, `MARKET` | Лимитная исполняется по цене не хуже указанной, остаток может встать в стакан; рыночная исполняется по любым встречным ценам и в стакан не ставится |
| `TimeInForce` | `GTC`, `IOC`, `FOK` | GTC — остаток стоит до отмены; IOC — матчится сразу, остаток отменяется; FOK — либо целиком немедленно, либо полное отклонение |
| `OrderStatus` | `RESTING`, `PARTIALLY_FILLED`, `FILLED`, `CANCELED`, `REJECTED` | Итоговый статус в `MatchResult` и отчёте |

Плюс флаг **POST_ONLY** (только для `LIMIT`): заявка обязана лишь добавлять ликвидность — если она сразу скроссила бы стакан, она отклоняется. Причины отклонения/отмены — `RejectReason`: `NONE`, `POST_ONLY_WOULD_CROSS`, `FOK_NOT_FILLABLE`, `NO_LIQUIDITY`, `UNKNOWN_ORDER`, `SELF_TRADE_PREVENTED`.

### Алгоритм `process(orderId, ownerId, side, type, tif, postOnly, price, quantity, listener)`

1. `result.reset()` — переиспользуемый `MatchResult` очищается.
2. Выбирается встречная сторона: для `BUY` — `asks`, для `SELL` — `bids`.
3. **Предварительные проверки** (до матчинга, стакан не трогается):
   - POST_ONLY: `wouldCross(side, price, opposite)` ищет лучшую **живую** (не отменённую) встречную цену (`bestLivePrice`) и проверяет пересечение с лимитом; при пересечении — `REJECTED` / `POST_ONLY_WOULD_CROSS`;
   - FOK: `fillableQuantity(side, type, price, quantity, ownerId)` проходит встречные уровни и суммирует немедленно исполнимый объём — с учётом лимитной цены, отменённых надгробий и STP (накопление обрывается на первой встречной заявке того же владельца, как и матчинг); если объёма меньше `quantity` — `REJECTED` / `FOK_NOT_FILLABLE`.
4. Пока есть неисполненный остаток и встречная сторона не пуста:
   - берётся лучший уровень (`opposite.firstEntry()`);
   - для `LIMIT` — проверка `crosses(side, price, bestPrice)`: покупка кроссит, если `limitPrice >= bookPrice`, продажа — если `limitPrice <= bookPrice`; иначе матчинг заканчивается (`MARKET` цену не проверяет);
   - внутри уровня заявки-мейкеры исполняются в порядке FIFO (`peekFirst`): отменённые «надгробия» лениво выбрасываются из очереди; если сработала STP (`ownerId` агрессора ненулевой и совпадает с `ownerId` мейкера) — матчинг останавливается целиком; иначе объём сделки — `min(remaining, maker.remainingQuantity())`, сделка выполняется **по цене мейкера** (`bestPrice`), фиксируется в `result.recordTrade()` и, если задан, в колбэке `TradeListener.onTrade(takerOrderId, makerOrderId, price, quantity)`;
   - полностью исполненный мейкер удаляется из очереди (`pollFirst`) и из `ordersById`, опустевший уровень — из `TreeMap` (`pollFirstEntry`).
5. **Финализация.** Остаток может встать в стакан только у `LIMIT` + `GTC` без срабатывания STP: заявка кладётся в очередь своего уровня (`rest()`, `computeIfAbsent` + `addLast`) и в `ordersById`, статус — `PARTIALLY_FILLED` (что-то исполнилось) или `RESTING` (ничего). Иначе: остатка нет — `FILLED`; исполнилось частично (IOC/MARKET/STP, остаток отменён) — `PARTIALLY_FILLED` с `leavesQuantity = 0`; не исполнилось ничего — `CANCELED` с причиной `SELF_TRADE_PREVENTED` (STP), `NO_LIQUIDITY` (пустой стакан для `MARKET`) или `NONE`.

### Отмена за O(1): `cancel(orderId)` и надгробия

Отмена не ищет заявку в очередях уровней. `cancel(orderId)` удаляет её из индекса `ordersById`, а `Order.cancel()` помечает заявку «надгробием» (tombstone) и обнуляет остаток; физически из `ArrayDeque` уровня она выбрасывается **лениво** — когда до неё дойдёт матчинг (или `fillableQuantity`). Результат — `CANCELED` с отменённым остатком в `leavesQuantity`; неизвестный `orderId` — `REJECTED` / `UNKNOWN_ORDER`. Публичные срезы стакана учитывают надгробия: `bestBid()`/`bestAsk()` возвращают лучшую цену с живой заявкой, `bidVolumeAt()`/`askVolumeAt()` суммируют только живые остатки, `openOrders()` — размер индекса.

### Защита от самоторговли (STP)

STP ключуется на `ownerId`: если у агрессора `ownerId != 0` и он совпадает с `ownerId` встречного мейкера, матчинг останавливается — участник не торгует сам с собой. Заявка со `ownerId = 0` отключает STP (профиль бенчмарка). Остаток агрессора после STP в стакан **не** ставится: результат — `PARTIALLY_FILLED` (если до столкновения что-то исполнилось) либо `CANCELED` / `SELF_TRADE_PREVENTED`.

### MatchResult и single-writer

`MatchResult` — изменяемый объект-аккумулятор (`status` типа `OrderStatus`, `rejectReason`, `filledQuantity`, `leavesQuantity`, `tradeCount`, `lastTradePrice`), живущий как поле `OrderBook` и переиспользуемый между вызовами `process()`/`cancel()`: результат валиден только до следующего вызова, зато на горячем пути не создаётся мусор. По той же причине сделки отдаются через колбэк `TradeListener`, а не через возврат коллекции. `leavesQuantity` — остаток, оставшийся жить в стакане (для `RESTING`/`PARTIALLY_FILLED` GTC) или отменённый (для `CANCELED` по команде отмены).

`OrderBook` **не потокобезопасен** намеренно — он рассчитан на принцип единственного писателя (single-writer): весь стакан живёт в одном потоке матчинг-движка, что убирает любую синхронизацию из горячего пути.

### Несколько инструментов: `MatchingEngine`

`MatchingEngine` — фасад на несколько инструментов: держит `Int2ObjectHashMap<OrderBook>` из Agrona (примитивные `int`-ключи, без боксинга), где ключ — `symbolId`. Стакан создаётся лениво при первом обращении (`book(symbolId)`, `computeIfAbsent`); `process(symbolId, orderId, ownerId, side, type, tif, postOnly, price, quantity, listener)` и `cancel(symbolId, orderId)` просто маршрутизируют вызов в стакан нужного инструмента; `symbolCount()` — число созданных стаканов. Как и `OrderBook`, движок рассчитан на единственный поток-писатель — один поток обслуживает **все** инструменты.

### Честная оговорка про аллокации

Ключи `TreeMap<Long, …>` — боксированные `Long`: каждый **новый** ценовой уровень стоит одной аллокации `Long` (плюс узла дерева и `ArrayDeque`). Поиск и матчинг по уже существующим уровням боксинга ключей при `firstEntry()`/`firstKey()` не добавляют, но `book.get(price)` и `computeIfAbsent(order.price(), …)` боксят аргумент. Кроме того, каждая заявка, встающая в стакан, — это `new Order(...)`. Индекс `ordersById` (`Long2ObjectHashMap`) и карта стаканов в `MatchingEngine` (`Int2ObjectHashMap`) уже примитивные и ключей не боксят. Это осознанный компромисс «простота против нуля аллокаций»; продакшен-вариант — примитивные сортированные коллекции для уровней (например, `Long2ObjectRBTreeMap` из fastutil) и пул объектов `Order`.

## 3. Бинарный протокол

`OrderCodec` — ручной flyweight-кодек без объектов и сериализации: поля пишутся и читаются напрямую по фиксированным смещениям в буферах Agrona (`MutableDirectBuffer` / `DirectBuffer`), обычно off-heap. Порядок байт — **little-endian** (нативный для x86/ARM), длина сообщения фиксированная — **56 байт** (`MESSAGE_LENGTH`), поля выровнены по 8 байт.

Три типа сообщений (раскладка из javadoc класса):

**NEW_ORDER (msgType = 1), 56 байт**

| Смещение | Тип | Поле |
|---:|---|---|
| 0 | byte | msgType |
| 1 | byte | side (0=BUY, 1=SELL) |
| 2 | byte | orderType (0=LIMIT, 1=MARKET) |
| 3 | byte | timeInForce (0=GTC, 1=IOC, 2=FOK) |
| 4 | byte | flags (бит 0 — `FLAG_POST_ONLY`) |
| 8 | long | orderId |
| 16 | long | price (тики) |
| 24 | long | quantity |
| 32 | int | symbolId |
| 36 | int | ownerId |
| 40 | long | originTimestampNanos |
| 48 | long | reserved |

**CANCEL (msgType = 3), 56 байт**

| Смещение | Тип | Поле |
|---:|---|---|
| 0 | byte | msgType |
| 1 | — | выравнивание |
| 8 | long | orderId |
| 32 | int | symbolId |
| 40 | long | originTimestampNanos |

**REPORT (msgType = 2), 56 байт**

| Смещение | Тип | Поле |
|---:|---|---|
| 0 | byte | msgType |
| 1 | byte | status (код `OrderStatus`: 0=RESTING … 4=REJECTED) |
| 2 | byte | rejectReason (код `RejectReason`) |
| 8 | long | orderId |
| 16 | long | filledQuantity |
| 24 | long | lastTradePrice (тики) |
| 32 | int | symbolId |
| 40 | long | originTimestampNanos (эхо из заявки/отмены) |
| 48 | long | leavesQuantity |

Смещения переиспользуются между типами сообщений (side/status на 1, orderType/rejectReason на 2, price/filledQuantity на 16, quantity/lastTradePrice на 24), но у каждого поля — свой именованный аксессор: `price()`, `filledQuantity()`, `flags()`, `isPostOnly()` (проверка маски `FLAG_POST_ONLY = 0x01`) и т.д. Поле `originTimestampNanos` — `System.nanoTime()` отправителя; движок эхо-копирует его в отчёт, что и позволяет мерить round-trip.

Чтение из фрагмента Aeron — zero-copy: `FragmentHandler` получает `DirectBuffer` + offset прямо из log buffer, декодирование не копирует байты. В продакшене такой ручной кодек обычно заменяют на сгенерированный [SBE](https://github.com/aeron-io/simple-binary-encoding) — та же идея flyweight поверх буфера, но со схемой, версионированием и кодогенерацией.

## 4. Транспорт Aeron

### AeronConfig

`AeronConfig` — record `(label, ingressChannel, ingressStreamId, egressChannel, egressStreamId)` с фабрикой `fromSpec(spec, basePort)`:

| Спецификация | Ingress | Egress | Stream id |
|---|---|---|---|
| `ipc` | `aeron:ipc` | `aeron:ipc` | 10 / 20 |
| `udp` | `aeron:udp?endpoint=localhost:<basePort>` | `aeron:udp?endpoint=localhost:<basePort+1>` | 10 / 20 |

Для IPC оба потока идут по одному каналу разделяемой памяти и различаются только stream id (`INGRESS_STREAM_ID = 10`, `EGRESS_STREAM_ID = 20`); для UDP — два эндпоинта на соседних портах. Любая другая спецификация — `IllegalArgumentException`.

### Media driver и публикации

`LatencyBenchmark` поднимает **встроенный** media driver: `MediaDriver.launchEmbedded()` с `ThreadingMode.SHARED` и удалением каталога Aeron при старте/остановке (`dirDeleteOnStart` / `dirDeleteOnShutdown`). Клиент `Aeron.connect()` подключается к нему по имени каталога.

Публикации создаются как `ExclusivePublication` (`addExclusivePublication`) — вариант `Publication` для единственного потока-издателя, без внутренней синхронизации, что дешевле обычной multi-producer публикации. Подписки — обычные `Subscription`.

### MatchingEngineService как Agent

`MatchingEngineService` реализует `org.agrona.concurrent.Agent` (`roleName() = "matching-engine"`) и запускается через `AgentRunner` с `BusySpinIdleStrategy` на выделенном потоке — единственном потоке, владеющем мультиинструментным `MatchingEngine` и всеми его стаканами (single-writer).

Цикл работы:

- `doWork()` — `ingress.poll(fragmentHandler, FRAGMENT_LIMIT)` с лимитом 16 фрагментов за проход;
- `onMessage(...)` (фрагмент-хендлер) диспетчеризует по `msgType`: `MSG_NEW_ORDER` → `onNewOrder(...)`, `MSG_CANCEL` → `onCancel(...)`, неизвестные типы игнорируются;
- `onNewOrder(...)`: все поля заявки (включая `symbolId`, `ownerId`, `OrderType`, `TimeInForce`, флаг POST_ONLY) декодируются `OrderCodec` прямо из буфера фрагмента, заявка прогоняется через `engine.process(symbolId, ..., null)` (без `TradeListener`); `onCancel(...)`: декодируются `orderId` и `symbolId`, вызывается `engine.cancel(symbolId, orderId)`. В обоих случаях результат публикуется отчётом REPORT (`status`, `rejectReason`, `filledQuantity`, `lastTradePrice`, `leavesQuantity`, эхо `originTimestamp`);
- `publishReport()` кодирует отчёт в переиспользуемый выровненный на 64 байта off-heap `UnsafeBuffer` (`outBuffer`) и обрабатывает backpressure: при отрицательном результате `egress.offer(...)` поток спинит (`Thread.onSpinWait()`) до успеха; при `Publication.CLOSED` / `MAX_POSITION_EXCEEDED` либо после `MAX_PUBLISH_SPINS` (2 000 000) итераций отчёт отбрасывается и инкрементируется счётчик `publishFailures`.

Счётчики `processedOrders` / `processedCancels` / `publishFailures` и сам `engine()` доступны бенчмарку для итоговой статистики.

## 5. Методология бенчмарка

`LatencyBenchmark.main()` собирает конфигурацию (транспорт из первого аргумента или `-Dorderbook.transport`, порт из `-Dorderbook.udp.basePort`, по умолчанию 40123), поднимает media driver, четыре конечные точки Aeron, движок и консьюмера, дожидается соединения всех каналов (`awaitConnected`, таймаут 10 с) и прогоняет три фазы:

1. **Warmup** — `orderbook.warmup` (по умолчанию 200 000) сообщений на максимальной скорости, без записи метрик: прогрев JIT и заполнение стакана. После warmup — пауза `LockSupport.parkNanos(1 c)`, чтобы асинхронная JIT-компиляция и GC устаканились до замеров и их паузы не попали в latency-фазу (иначе CO-коррекция раздувает хвост).
2. **Latency** — `orderbook.latency.messages` (300 000) сообщений с фиксированным темпом `orderbook.latency.rate` (50 000 msg/s). Отправитель пейсится относительно **единой временной базы**: момент отправки i-го сообщения — `start + i * intervalNanos`, ожидание — спином. Задержки пишутся в `HdrHistogram` (диапазон 1 нс — 60 с, 3 значащие цифры).
3. **Throughput** — `orderbook.throughput.messages` (1 000 000) сообщений без ограничения темпа (насыщение канала); пропускная способность = messages / (nanoTime получения последнего отчёта − nanoTime отправки первой заявки).

**Профиль нагрузки.** Все фазы шлют обычные лимитные GTC-заявки одного инструмента (`OrderType.LIMIT`, `TimeInForce.GTC`, без POST_ONLY, `symbolId = 0`, `ownerId = 0` — STP выключен), чтобы числа были сопоставимы между прогонами; цены — вокруг `MID_PRICE` (10 000 ± 10 тиков), объёмы 1–10.

**Измерение RTT.** В каждую заявку зашивается `System.nanoTime()` отправителя (`originTimestampNanos`); движок эхо-копирует его в отчёт; `EgressConsumer` на своём потоке (`egress-consumer`, busy-spin poll по 32 фрагмента) считает `rtt = System.nanoTime() - originTimestamp` в момент получения. Это end-to-end round-trip: издатель → ingress → матчинг → egress → консьюмер.

**Коррекция coordinated omission.** Двойная защита: (а) пейсинг от единой временной базы — отставший отправитель не сдвигает расписание последующих сообщений; (б) в latency-фазе консьюмер пишет значения через `histogram.recordValueWithExpectedInterval(rtt, expectedIntervalNanos)`, которая до-заполняет гистограмму «пропущенными» замерами, если наблюдаемая задержка превысила ожидаемый интервал. Между фазами прогресс отслеживается счётчиком `consumer.received()` (`awaitReceived`, таймаут 120 с); гистограмма читается основным потоком копией (`histogramCopy()`) после `stopRecording()`.

**Результаты.** Сводка (p50/p90/p99/p99.9/max в мкс, msg/s, МБ/с, счётчики движка, уровни bid/ask) печатается в консоль, а полный JSON — перцентили latency, распределение (`percentiles(5)`), throughput, метаданные JVM/OS/cores — сохраняется в `target/benchmark/results-<transport>.json` (например, `results-ipc.json`).

## 6. Как запускать

Параметры — системные свойства JVM (`-D...`):

| Свойство | По умолчанию | Назначение |
|---|---:|---|
| `orderbook.transport` | `ipc` | Транспорт: `ipc` (разделяемая память) или `udp` (localhost-петля). Первый аргумент CLI имеет приоритет |
| `orderbook.udp.basePort` | `40123` | Базовый порт для UDP (ingress = basePort, egress = basePort+1) |
| `orderbook.warmup` | `200000` | Сообщений в фазе прогрева |
| `orderbook.latency.messages` | `300000` | Сообщений в latency-фазе |
| `orderbook.latency.rate` | `50000` | Целевой темп latency-фазы, msg/s |
| `orderbook.throughput.messages` | `1000000` | Сообщений в throughput-фазе |

Запуск через скрипт:

```bash
scripts/run-benchmark.sh              # ipc по умолчанию
scripts/run-benchmark.sh udp
scripts/run-benchmark.sh ipc -Dorderbook.latency.rate=100000 -Dorderbook.warmup=100000
```

Скрипт при необходимости компилирует проект (`mvn -q compile`) и собирает classpath (`mvn dependency:build-classpath` → `target/cp.txt`), затем запускает `com.akaibo.orderbook.bench.LatencyBenchmark`. JVM можно переопределить переменной окружения `JAVA`.

**Требование Java 17: `--add-opens`.** Aeron/Agrona работают с off-heap памятью через внутренние API JDK, закрытые модульной системой, поэтому скрипт открывает пакеты:

```
--add-opens java.base/sun.nio.ch=ALL-UNNAMED
--add-opens java.base/java.nio=ALL-UNNAMED
--add-opens java.base/java.lang.reflect=ALL-UNNAMED
--add-opens java.base/jdk.internal.misc=ALL-UNNAMED
```

Дополнительно выставляются `-Dagrona.disable.bounds.checks=true` (отключение проверок границ буферов Agrona), `-XX:+UseParallelGC` и фиксированная предзатронутая куча `-Xms2g -Xmx2g -XX:+AlwaysPreTouch` — чтобы изменение размера кучи и GC не приходились на окно замера. При ручном запуске без скрипта флаги `--add-opens` обязательны — иначе Aeron упадёт при инициализации off-heap буферов.

Зависимости (см. `pom.xml`): `aeron-driver` / `aeron-client` 1.52.2, `agrona` 2.5.0, `HdrHistogram` 2.2.2; JSON результатов пишется через `io.vertx.core.json` из стека Vert.x 4.5.10.
