# Tomato Live

Tomato Live is a food delivery backend. Customers place orders, a signed mock payment confirms each order, and a RabbitMQ worker offers ready orders to nearby riders. Customers follow the delivery over Server-Sent Events (SSE) and can ask Gemini about order status or delays.

One Spring Boot application contains the HTTP API, dispatch consumer, expiry scheduler and SSE gateway. PostgreSQL stores orders and assignments. Redis GEO stores rider positions.

[Architecture and ER diagram](ARCHITECTURE.md) | [Database schema](database/schema.sql) | [API examples](API.md) | [Tests and simulators](TESTING.md)

## Project structure

```text
tomato-live/
|-- .mvn/wrapper/                  Maven wrapper configuration
|-- database/
|   `-- schema.sql                 PostgreSQL tables, constraints and indexes
|-- scripts/
|   |-- api_test_simulator.py      Checks 19 API operations using evaluation actors
|   |-- ai_support_simulator.py    Checks Gemini tool calls and order access
|   `-- load_simulator.py          Simulates moving riders and deliveries
|-- src/
|   |-- main/
|   |   |-- java/com/tomato/
|   |   |   |-- TomatoLiveApplication.java
|   |   |   |-- admin/             Summary metrics
|   |   |   |-- auth/              Registration, login and JWT security
|   |   |   |-- common/            Shared errors and response types
|   |   |   |-- config/            RabbitMQ, OpenAPI and admin bootstrap
|   |   |   |-- customer/          Customer profiles
|   |   |   |-- dispatch/          Queue worker, rider offers and expiry
|   |   |   |-- eval/              Evaluation actor creation
|   |   |   |-- location/          Redis GEO and rider heartbeats
|   |   |   |-- order/             Order creation, access and transitions
|   |   |   |-- payment/           Signed webhooks and payment status
|   |   |   |-- restaurant/        Restaurant profiles and coordinates
|   |   |   |-- rider/             Rider profiles and API routes
|   |   |   |-- support/           Gemini tools and delay classification
|   |   |   `-- tracking/          SSE streams and ETA calculations
|   |   `-- resources/
|   |       |-- application.properties
|   |       `-- META-INF/          Spring configuration metadata
|   `-- test/java/com/tomato/
|       |-- BugRegressionTests.java
|       |-- TomatoLiveApplicationTests.java
|       `-- TomatoLiveIntegrationTests.java
|-- .env.example                   Local configuration template
|-- .gitattributes
|-- .gitignore
|-- API.md
|-- ARCHITECTURE.md
|-- HELP.md
|-- README.md
|-- TESTING.md
|-- mvnw
|-- mvnw.cmd
`-- pom.xml                        Maven dependencies and build settings
```

## Run locally

The commands below use Windows CMD with Ubuntu in WSL for Redis and RabbitMQ. Use the directory containing `pom.xml` for every project command. On Linux or macOS use `sh ./mvnw` in place of `mvnw.cmd`, `cp` for `copy`, and `python3` for `python`.

### 1. Clone and check prerequisites

Install Git, JDK 25, PostgreSQL 17 with its command-line tools, Redis 7 or newer and RabbitMQ. Python 3.10+ is recommended for the optional simulators. The Maven wrapper downloads Maven and dependencies on first use.

Replace `YOUR_GITHUB_USERNAME` with the repository owner or use the HTTPS URL from GitHub's Code menu.

```cmd
git clone https://github.com/chandunimmakayala9390-blip/tomato-live.git
cd tomato-live
java -version
mvnw.cmd -version
psql --version
```

If CMD cannot find `psql`, run `set "PATH=C:\Program Files\PostgreSQL\17\bin;%PATH%"` in the same window. Check that Maven reports Java 25.

### 2. Start the local services

Start PostgreSQL on Windows. In Ubuntu WSL, install Redis and RabbitMQ if necessary, then start both services. Keep WSL running.

```bash
sudo apt update
sudo apt install redis-server rabbitmq-server
sudo service redis-server start
sudo service rabbitmq-server start
redis-cli ping
sudo rabbitmq-diagnostics -q ping
```

The application expects PostgreSQL on port 5432, Redis on 6379 and RabbitMQ on 5672. Use the AMQP port for RabbitMQ. The management dashboard is optional.

### 3. Initialize a new database

**Skip this step if your database already contains the Tomato Live tables.** The SQL is a one-time bootstrap for an empty database. Hibernate runs with `ddl-auto=none`. The server will not create or migrate tables at startup.

```cmd
createdb -h localhost -U postgres tomato_live
psql -X -h localhost -U postgres -d tomato_live -v ON_ERROR_STOP=1 -1 -f database/schema.sql
psql -h localhost -U postgres -d tomato_live -c "\dt public.*"
```

Expect nine tables. The import runs in one transaction and includes identity sequences, foreign keys, checks and partial unique indexes. Use the same database owner for local setup and the application, or grant your application role access to the tables and sequences.

### 4. Configure the application

Copy the template once. Keep an existing `.env` intact.

```cmd
if not exist .env copy .env.example .env
python -c "import secrets,base64; print(base64.b64encode(secrets.token_bytes(32)).decode())"
```

Paste the generated value into `JWT_SECRET`. Without Python, use `openssl rand -base64 32`. Enter your own `DB_PASSWORD` and adjust the other connection settings as needed. The app reads `.env` as a Java properties file. Use unquoted values. Environment variables override the file.

| Feature                       | Required settings                                                                                               |
| ----------------------------- | --------------------------------------------------------------------------------------------------------------- |
| Startup                       | Database credentials, a Base64 JWT secret of at least 32 decoded bytes, reachable Redis and RabbitMQ            |
| Evaluation and load simulator | `EVAL_ENDPOINTS_ENABLED=true` and `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`                                 |
| AI support                    | `GEMINI_API_KEY` with access to `GEMINI_MODEL`. Default model is `gemini-3.5-flash-lite`                        |
| Optional administrator        | Set `ADMIN_EMAIL` and `ADMIN_PASSWORD` before startup to create a new admin. Existing accounts keep their roles |

The actor endpoint issues tokens without authentication. Enable it only for controlled evaluation. The published mock signing secret is shared by design. Use synthetic data only. Keep personal credentials in the ignored `.env` file. See [.env.example](.env.example) for all tuning options.

### 5. Start Spring Boot

```cmd
mvnw.cmd spring-boot:run
```

Wait for `Started TomatoLiveApplication` and open [Swagger UI](http://localhost:8080/docs) or [OpenAPI JSON](http://localhost:8080/v3/api-docs). Restart after changing settings. There are 20 HTTP operations on 18 paths with evaluation enabled.

### 6. Try the complete workflow

With evaluation enabled and the mock secret configured, keep Spring Boot running and open a second CMD in the project directory.

**Optional smoke test** (10 orders, 5 riders)

```cmd
python scripts\load_simulator.py --orders 10 --riders 5
```

**G2 workload** (200 orders, 100 moving riders)

```cmd
python scripts\load_simulator.py --orders 200 --riders 100
```

**Evaluation stress test** (300 orders, 100 moving riders)

```cmd
python scripts\load_simulator.py --orders 300 --riders 100
```

The evaluation target is 300 orders in two minutes with zero double assignments. Measure total wall time separately because the simulator timer excludes actor creation and initial location pings.

The script creates actors, sends location pings, places orders, signs webhooks and moves orders through pickup and delivery. Compare the created and delivered counts and check that double assignments are zero. Generated records remain in PostgreSQL. For the full workload, race tests and AI checks, follow [TESTING.md](TESTING.md).

## Troubleshooting

| Symptom                              | First check                                                                                                          |
| ------------------------------------ | -------------------------------------------------------------------------------------------------------------------- |
| Missing relation or constraint       | Confirm `DB_URL` points to the database initialized in step 3                                                        |
| JWT key or Base64 error              | Generate a new key, save it in `.env` beside `pom.xml` and restart                                                   |
| No evaluation hook in Swagger        | Check `EVAL_ENDPOINTS_ENABLED` in both the shell and file, then restart                                              |
| Redis or RabbitMQ connection refused | Check WSL services, localhost forwarding and the configured ports                                                    |
| Orders stay READY                    | Check payment, RabbitMQ consumer logs, rider heartbeats, search radius and available capacity                        |
| Webhook rejected                     | Match the secret, system clock, exact signed bytes and order amount                                                  |
| AI returns 503 or 502                | Check the API key for 503. For 502 inspect the returned message for model, quota, permissions or connectivity errors |

## Operational limits

- This is a mock payment workflow. Customers supply item prices. There is no independent menu price lookup or automatic refund on cancellation.
- Dispatch publishes after database commit. A broker outage in that window can leave a ready order without a queued job. Exhausted retries require intervention.
- SSE subscriptions live in application memory. Run a single instance for this setup.
- The AI service validates order access before serving tool data. Generated wording can vary. Review the returned facts and tool calls alongside the answer.
