# Configuration

The whole configuration is read once, in `main`, before anything is started. A wrong configuration stops the
service with a message that names the missing/invalid property and where it was read from (secret values are never
printed), exit code 2.

Every part is a Java `.properties` file. It is searched in this order:

1. the file whose path is in the environment variable (the file must exist);
2. the classpath resource (`src/main/resources`, inside the jar).

| Part       | Environment variable           | Resource                | Required |
|------------|--------------------------------|-------------------------|----------|
| database   | `PATH_TO_DATABASE_PROPERTIES`  | `/database.properties`  | yes      |
| comparing  | `PATH_TO_COMPARING_PROPERTIES` | `/comparing.properties` | yes      |
| s3         | `PATH_TO_S3_PROPERTIES`        | `/s3.properties`        | yes      |
| server     | `PATH_TO_SERVER_PROPERTIES`    | `/server.properties`    | no       |

## database

| Property              | Required | Default | Description                                       |
|-----------------------|----------|---------|---------------------------------------------------|
| `url`                 | yes      |         | JDBC url                                          |
| `driver`              | yes      |         | JDBC driver class, e.g. `com.mysql.cj.jdbc.Driver` |
| `user`, `password`    | yes      |         |                                                   |
| `maximumPoolSize`     | no       | 10      | max connections in the HikariCP pool              |
| `connectionTimeoutMs` | no       | 30000   | how long to wait for a free connection            |
| `maxLifetimeMs`       | no       | 600000  | a connection is recycled after this time; `0` = never, otherwise at least 30000 |
| `keepaliveTimeMs`     | no       | 180000  | an idle connection is pinged this often so the network does not drop it; `0` = off, otherwise at least 10000 and less than `maxLifetimeMs` |
| `validationTimeoutMs` | no       | 5000    | how long a liveness check of a connection may take; at least 250 (capped by `connectionTimeoutMs`) |

## comparing

`width` and `height` (both required): images bigger than that are scaled down; a value `<= 0` means "no limit".
Only one of them can be positive.

## s3

`accessKey`, `secretKey`, `region`, `bucketName` (required); `endpoint` and `pathStyleAccess` (optional, for
LocalStack / MinIO).

## server

The gRPC port is, in this order: environment variable `SERVER_PORT`, property `port` of the server properties,
the default `50055`.

The port of the HTTP `/metrics` endpoint for Prometheus (see [metrics.md](metrics.md)) is, in this order:
environment variable `METRICS_PORT`, property `metricsPort`, the default `9090`. `-1` switches the endpoint off.

## Shutdown

On `SIGTERM`/`SIGINT` the gRPC server stops accepting new calls and waits up to 30 seconds for the running ones,
then the comparing pool, the database connection pool and the S3 client are closed.
