# Apache Camel: Telemetry demo
This directory contains sources of demo apps based on Apache Camel with OpenTelemetry.
![Demo case](.img/telemetry-light.png#gh-light-mode-only)
![Demo case](.img/telemetry-dark.png#gh-dark-mode-only)

The environment is the following:
-  Demo apps:
    - [Trip booking app](TripBooking)
    - [Flight booking app](FlightBooking)
    - [Hotel booking app](HotelBooking)
    - [Car booking app](CarBooking)
- Apache Kafka
- Jaeger
- OpenTelemetry Collector
- Prometheus
- Grafana
- FileBeat
- ElasticSearch
- Grafana, including:
    - Preconfigured datasources for Jaeger, Prometheus and ElasticSearch
    - Dashboard for Apache Camel apps
    - Dashboard for Logs from ElasticSearch
    - Dashboard for Jaeger

## How the telemetry is wired
Each app runs with the OpenTelemetry Java agent and `camel-opentelemetry-starter`. The agent provides the SDK, the exporters and the HTTP and Kafka client instrumentation; the starter adds Camel route spans.

| Signal | Path |
|---|---|
| Traces | OTel Java agent → OTLP gRPC → OTel Collector → Jaeger |
| Metrics | Micrometer OTLP registry over HTTP (`:4318`: JVM, process, system, HTTP server, Camel, logback) and OTel Java agent over gRPC (`:4317`: Kafka client, HTTP) → OTel Collector → Prometheus exporter (`:8889`) → Prometheus |
| Logs | stdout (logback pattern includes the trace and span IDs) → Filebeat → Elasticsearch |

The agent's runtime (JVM) metrics are turned off with `OTEL_INSTRUMENTATION_RUNTIME_TELEMETRY_ENABLED=false`, because Micrometer already exports JVM metrics under the same Prometheus names.

The `OTEL_*` variables are only for the agent. Spring Boot 4.1 can read them too and would then send the Micrometer metrics to the gRPC port of `OTEL_EXPORTER_OTLP_ENDPOINT`, so `management.opentelemetry.map-environment-variables=false` turns this off in `application.properties`.

Prometheus scrapes the collector, not the apps, so the app's `service.name` (`OTEL_SERVICE_NAME`) appears as the `exported_job` label. The dashboard panels and the Jaeger trace-to-metrics link filter on this label. The dashboard's Application variable and the Jaeger link take their value from the `application` resource attribute (`OTEL_RESOURCE_ATTRIBUTES`). So `OTEL_SERVICE_NAME` and `application` must stay equal for each app; if they differ, the whole dashboard and the Jaeger link show no data.

## Running
You may want to remove any old containers to start clean:
```
docker rm -f kafka prometheus grafana elasticsearch jaeger otel-collector filebeat trip-booking-app car-booking-app flight-booking-app hotel-booking-app
```
We suggest using two terminal windows to start the following components: 
- infrastructure components
- demo apps
### Startup infrastructure components
```
docker-compose -f compose.yml -f compose.infra.yml up --remove-orphans
```
### Startup demo apps
```
docker-compose -f compose.yml -f compose.demo-apps.yml up
```
This uses the published images. To run your local source code instead, add `--build`:
```
docker-compose -f compose.yml -f compose.demo-apps.yml up --build
```
## Testing
Testing tools are following:
- Any HTTP client (web browser, curl, httpie, postman etc.)
- Apache JMeter for generation load 
#### cURL
Sync communication (over HTTP):
```
curl http://127.0.0.1:8080/camel/bookTrip
```
If a booking app is down or too slow, the response is `502` with a JSON error. You can stop one app (for example `docker stop hotel-booking-app`) to see a failed trace in Jaeger.

Async communication (over Kafka):
```
curl http://127.0.0.1:8080/camel/asyncBookTrip
```
The response is `202` with a `tripId`. The trip booking app sends this ID in a Kafka header, and the other apps return it, so responses of parallel requests are not mixed. The result is written to the log of the trip booking app:
```
docker logs trip-booking-app | grep <tripId>
```
If not all three responses arrive within 10 seconds (`trip.aggregation.timeout`), the app logs an incomplete trip as a warning.

#### Trip operations
`bookTrip` and `asyncBookTrip` return a random sample and store nothing, so you can use them for load tests. The optional query parameters `destination`, `startDate`, `endDate` (`yyyy-MM-dd`) and `travellers` work here too.

The operations below work with real bookings. The apps keep them in memory, so they are lost after a restart, and you can run only one instance of each app.

| Operation | Request |
|---|---|
| Search offers | `GET /camel/trips/offers` with the query parameters above |
| Create a trip over HTTP | `POST /camel/trips` |
| Create a trip over Kafka | `POST /camel/trips?async=true` returns `202`, then read the trip to get the result |
| List trips, read a trip | `GET /camel/trips`, `GET /camel/trips/{tripId}` |
| Cancel a trip | `DELETE /camel/trips/{tripId}` |

All fields are optional. Missing values are random, and without a `car`, `flight` or `hotel` name the cheapest one is booked:
```
curl -X POST http://127.0.0.1:8080/camel/trips -H 'Content-Type: application/json' \
  -d '{"destination": "Rome", "travellers": 2, "hotel": "Hilton"}'
```
Cars, seats and rooms are limited (`car.stock`, `flight.stock` and `hotel.stock` in `application.properties`). If one app cannot confirm its part, the trip booking app cancels the bookings in the other apps (Saga pattern). To see this in Jaeger, book for 30 people: there are enough cars and seats, but not enough rooms.
```
curl -X POST http://127.0.0.1:8080/camel/trips -H 'Content-Type: application/json' -d '{"travellers": 30}'
```
| Trip status | Meaning | HTTP status of `POST` |
|---|---|---|
| `PENDING` | Waiting for the Kafka responses | `202` |
| `CONFIRMED` | All three bookings are made | `201` |
| `REJECTED` | Something is sold out, the other bookings are cancelled | `409` |
| `FAILED` | An app did not answer correctly or in time, the bookings are cancelled | `502` |
| `CANCELLED` | Cancelled with `DELETE` | |

#### Unit tests
The tests run the real Camel routes and need no Kafka broker:
```
mvn -f TripBooking/pom.xml test
```
#### Apache JMeter
You can find JMeter project by [the link](TripBooking/Demo.jmx).
