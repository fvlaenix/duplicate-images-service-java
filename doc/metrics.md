# Метрики сервиса (QUEEMPORIUM-33)

Сервис отдаёт метрики Prometheus сам: HTTP-эндпоинт `GET /metrics` на отдельном порту (по умолчанию **9090**, gRPC остаётся
на 50055). Реестр: Micrometer + Prometheus. Собирает их Prometheus из kube-prometheus-stack через ServiceMonitor,
манифесты лежат в [deploy/k8s](../deploy/k8s) (в кластер применяет владелец по процедуре хаба).

Зачем: время запроса, число кандидатов после SQL и число скачиваний из S3 раньше нигде не измерялись, а постфактум
их не восстановить (в логе только ошибки). Метрики копятся постоянно и отвечают на вопросы из QUEEMPORIUM-31 без
разовых SQL-замеров по прод-БД.

## Настройка

| Что | Как |
|-----|-----|
| Порт эндпоинта | переменная `METRICS_PORT`, затем свойство `metricsPort` в `server.properties`, затем 9090 |
| Выключить | `METRICS_PORT=-1` |
| Проверить локально | `curl -s localhost:9090/metrics \| grep ^duplicate_` |

Эндпоинт слушает все интерфейсы, отвечает только на `GET`/`HEAD /metrics`, ничего не пишет и не требует секретов.
Подробнее о конфигурации: [configuration.md](configuration.md).

## Метки: только ограниченные значения

Нигде нет меток с id картинок, сообщений, пользователей. Множества значений: `operation` = `add|check`;
`phase` = `sql|s3|compare`; `reason`, `limit`, `code`, `method` (методы gRPC) — малые фиксированные наборы;
`group` у `duplicate_group_rows` — не более 100 самых больших групп плюс одна серия `group="other"` (сумма остальных).

`operation`: `add` — `AddImageWithCheck` (поиск и вставка), `check` — `CheckImage` (только поиск). Для общей картины
суммируйте по нему: `sum without(operation) (...)`.

## Список метрик

Гистограммы Micrometer дают серии `_bucket{le}`, `_count`, `_sum` (и `_max` — максимум за последнее окно, для
графиков не нужен). Время везде в секундах.

### Поиск дубликатов

| Метрика | Тип | Метки | Смысл |
|---------|-----|-------|-------|
| `duplicate_search_seconds` | гистограмма | `operation`, `phase` | Время фаз поиска **на один запрос**. `sql`: запрос кандидатов (`selectSimilarImageConnected`). `s3` и `compare`: **сумма по кандидатам** запроса (они идут параллельно, до 16 одновременно, поэтому сумма может быть больше реального времени). Фазы `s3` и `compare` пишутся только для запросов с кандидатами |
| `duplicate_request_seconds` | гистограмма | `operation` | Полное время запроса внутри сервиса: декодирование, загрузка в S3, поиск, сравнение (без сети до клиента) |
| `duplicate_candidates` | гистограмма | `operation` | Число кандидатов после SQL (до S3). Бакеты: 0.5 (только нули), 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000 |
| `duplicate_found` | гистограмма | `operation` | Число найденных дубликатов после сравнения (те же бакеты) |
| `duplicate_s3_downloads` | гистограмма | `operation` | Сколько картинок скачано из S3 для одного запроса (те же бакеты) |
| `duplicate_candidate_load_failures_total` | счётчик | `reason` | Кандидат пропущен: `metadata_missing` (нет строки в БД) или `s3_unreadable` (нет файла в S3 или он не читается) |

### Картинки

| Метрика | Тип | Метки | Смысл |
|---------|-----|-------|-------|
| `duplicate_image_hashed_total` | счётчик | | Сколько раз посчитан хеш 8×8 (add и check). Знаменатель для доли плоских |
| `duplicate_image_flat_total` | счётчик | | Из них «плоских»: σ значений сетки 8×8 меньше 8. Такие картинки похожи на очень многие и дают много кандидатов |
| `duplicate_image_decode_failures_total` | счётчик | `reason` | Входящая картинка не декодируется, дубликаты для неё не ищутся. `io_exception` (исключение `ImageIO`) или `unsupported_format` (`ImageIO` вернул null: формат или цветовое пространство не поддерживаются) |
| `duplicate_image_scaled_total` | счётчик | `limit` | Сработал лимит `maxWidth`/`maxHeight` из `comparing.properties`: картинка уменьшена (`limit=width|height`) |

### Размер групп

| Метрика | Тип | Метки | Смысл |
|---------|-----|-------|-------|
| `duplicate_group_rows` | gauge | `group` | Число строк `ImageHash` в группе. Обновляется при старте и раз в сутки (`SELECT group, COUNT(*) ... GROUP BY group`, нагрузка пренебрежимо мала) |
| `duplicate_group_rows_updated_seconds` | gauge | | Unix-время последнего успешного обновления (0 = ещё не было). Если сильно отстаёт, значения `duplicate_group_rows` устарели |

### Блокировки и транзакции

| Метрика | Тип | Метки | Смысл |
|---------|-----|-------|-------|
| `duplicate_group_lock_wait_seconds` | гистограмма | | Сколько запрос ждал `GroupLocks` своей группы. Растёт, когда добавления в одну группу выстраиваются в очередь |
| `duplicate_add_transaction_seconds` | гистограмма | | Длительность транзакции добавления под блокировкой группы: запрос кандидатов + вставка |

### Стандартные

| Префикс | Откуда | Примеры |
|---------|--------|---------|
| `grpc_server_calls_total{method,code}`, `grpc_server_handling_seconds{method,code}` | перехватчик gRPC-сервера | число вызовов и время по методу и статусу (`OK`, `INTERNAL`, ...). Ошибки поиска внутри сервиса возвращаются в поле `error` ответа со статусом `OK`, их видно по логу, а не по `code` |
| `jvm_*`, `process_*`, `system_*` | Micrometer | `jvm_memory_used_bytes`, `jvm_gc_pause_seconds`, `jvm_threads_live_threads`, `process_cpu_usage`, `process_uptime_seconds`, `process_files_open_files` |
| `hikaricp_*{pool="duplicate-images-db"}` | HikariCP | `hikaricp_connections_active`, `hikaricp_connections_pending`, `hikaricp_connections_timeout_total`, `hikaricp_connections_acquire_seconds`, `hikaricp_connections_usage_seconds` |

## Примеры PromQL

Окно `[1d]` можно менять; после перезапуска пода счётчики обнуляются, `rate`/`increase` это учитывают.
Для двух значений `operation` ниже суммируем (`sum`), чтобы видеть общую картину; добавьте `{operation="add"}`, чтобы
смотреть только добавление.

### Вопросы из QUEEMPORIUM-31

```promql
# Доля запросов, у которых после SQL больше 50 кандидатов
1 - sum(rate(duplicate_candidates_bucket{le="50.0"}[1d])) / sum(rate(duplicate_candidates_count[1d]))

# Доля запросов без кандидатов вообще
sum(rate(duplicate_candidates_bucket{le="0.5"}[1d])) / sum(rate(duplicate_candidates_count[1d]))

# Число кандидатов: p50 / p95 / p99 (граница бакета, не точное значение)
histogram_quantile(0.95, sum by (le) (rate(duplicate_candidates_bucket[1d])))

# Среднее число скачиваний из S3 на запрос и доля запросов, где скачано больше 50 картинок
sum(rate(duplicate_s3_downloads_sum[1d])) / sum(rate(duplicate_s3_downloads_count[1d]))
1 - sum(rate(duplicate_s3_downloads_bucket{le="50.0"}[1d])) / sum(rate(duplicate_s3_downloads_count[1d]))

# Всего скачиваний из S3 за сутки (оценка трафика и стоимости GET)
sum(increase(duplicate_s3_downloads_sum[1d]))

# Доля плоских картинок (σ сетки 8×8 меньше 8)
sum(increase(duplicate_image_flat_total[7d])) / sum(increase(duplicate_image_hashed_total[7d]))

# Доля нечитаемых входящих картинок и разбивка по причинам
sum(increase(duplicate_image_decode_failures_total[7d])) / sum(increase(duplicate_request_seconds_count[7d]))
sum by (reason) (increase(duplicate_image_decode_failures_total[7d]))

# Как часто срабатывает лимит ширины/высоты (доля от всех запросов)
sum by (limit) (increase(duplicate_image_scaled_total[7d])) / scalar(sum(increase(duplicate_request_seconds_count[7d])))

# Размер групп сейчас, самая большая группа и рост за 30 суток
duplicate_group_rows
max(duplicate_group_rows)
delta(duplicate_group_rows[30d])
# прогноз размера через год при нынешнем росте (нужны данные за несколько недель)
predict_linear(duplicate_group_rows[30d], 365 * 86400)
```

### Время

```promql
# p95 запроса целиком и каждой фазы (s3 и compare — суммы по кандидатам)
histogram_quantile(0.95, sum by (le) (rate(duplicate_request_seconds_bucket[1d])))
histogram_quantile(0.95, sum by (le, phase) (rate(duplicate_search_seconds_bucket[1d])))

# Среднее время SQL-запроса кандидатов (главный вопрос по QUEEMPORIUM-32: растёт ли оно с размером группы)
sum(rate(duplicate_search_seconds_sum{phase="sql"}[1d])) / sum(rate(duplicate_search_seconds_count{phase="sql"}[1d]))

# Доля SQL-запросов дольше 1 секунды
1 - sum(rate(duplicate_search_seconds_bucket{phase="sql",le="1.0"}[1d])) / sum(rate(duplicate_search_seconds_count{phase="sql"}[1d]))

# Очередь на блокировке группы: p95 ожидания и p95 транзакции добавления
histogram_quantile(0.95, sum by (le) (rate(duplicate_group_lock_wait_seconds_bucket[1d])))
histogram_quantile(0.95, sum by (le) (rate(duplicate_add_transaction_seconds_bucket[1d])))
```

### Здоровье

```promql
# Данные размеров групп устарели больше чем на 2 суток (или не обновлялись ни разу)
time() - duplicate_group_rows_updated_seconds > 2 * 86400

# Кандидаты, которые не удалось загрузить (потерянные файлы в S3)
sum by (reason) (increase(duplicate_candidate_load_failures_total[1d]))

# Ошибочные gRPC-статусы
sum by (method, code) (rate(grpc_server_calls_total{code!="OK"}[1h]))

# Пул соединений: ждущие соединения и таймауты получения
max(hikaricp_connections_pending)
increase(hikaricp_connections_timeout_total[1d])

# Куча JVM
jvm_memory_used_bytes{area="heap"} / jvm_memory_max_bytes{area="heap"}
```

## Как проверить после выкатки

1. Prometheus → Status → Targets: цель `discord/duplicate-images` в состоянии `UP`.
2. `duplicate_group_rows` возвращает серии по группам (появляются сразу после старта).
3. После нескольких запросов в Discord растут `duplicate_request_seconds_count` и `duplicate_candidates_count`.

## Что метрики не покрывают

- Реальная нагрузка на MySQL (CPU, IOPS, буферный пул): это метрики RDS/CloudWatch, а не сервиса.
- Время `s3` и `compare` — сумма по кандидатам, а не реальная длительность запроса; реальное время смотрите по
  `duplicate_request_seconds`.
- Размер групп обновляется раз в сутки: для графика роста этого достаточно, для точного текущего числа — нет.
