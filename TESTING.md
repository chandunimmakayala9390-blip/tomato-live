# Verification guide

Use the [local setup](README.md) first. Run commands from the directory containing `pom.xml`. Use synthetic data and keep tokens and credentials out of shared logs.

## Check all 19 application operations

Start the backend with evaluation enabled and the mock secret from the README. For full coverage, configure Gemini and set `ADMIN_EMAIL` and `ADMIN_PASSWORD` for a local admin. To bootstrap a new admin, use an unused email and a unique password in the backend's ignored `.env` before startup. Restart after configuration changes.

```cmd
python scripts\api_test_simulator.py
```

The script uses the evaluation hook for setup only. It creates synthetic users and two orders, checks cancellation, verifies payment and duplicate handling, rejects the nearest rider's offer, accepts on the second rider and checks an SSE location and ETA update before delivery. It also calls live AI support using backend quota. Generated records remain in PostgreSQL.

The report counts each HTTP method and path once. Missing admin credentials skip the admin success check. A failed prerequisite may skip dependent checks. Exit code zero requires 19 passes. The default local run reads admin credentials and the webhook secret from the project `.env` or shell. For a remote HTTPS test server, pass `--base-url` and use dedicated test credentials in the shell. The script does not load the local file for remote URLs.

## Maven checks

Compile the application and test sources without executing tests.

```cmd
mvnw.cmd test-compile
```

Run just the isolated regression checks for tracking privacy, expiring access, subscription cleanup and null order items.

```cmd
mvnw.cmd "-Dtest=BugRegressionTests" test
```

### G1. Dispatch races and integration tests

The Spring integration suite starts an HTTP server on a random port. It writes database rows, updates Redis and consumes RabbitMQ messages. It attempts to remove the records it creates. Use dedicated local services with no unrelated workloads. Stop any running application connected to the same queues. A separate PostgreSQL database alone does not isolate Redis rider IDs or RabbitMQ messages.

For a new test database, run these commands once with PostgreSQL 17 tools on PATH.

```cmd
createdb -h localhost -U postgres tomato_live_test
psql -X -h localhost -U postgres -d tomato_live_test -v ON_ERROR_STOP=1 -1 -f database/schema.sql
```

Open a separate CMD for the test environment. Keep the credentials in `.env`. Use an unused Redis database number on a standalone Redis server. Run only against a dedicated RabbitMQ broker or virtual host.

```cmd
set "SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/tomato_live_test"
set "SPRING_DATA_REDIS_DATABASE=15"
mvnw.cmd test
```

The suite uses a test webhook secret and disables live Gemini calls in the integration class. The final Maven summary should report zero failures and errors. Reports are written to `target/surefire-reports`. To run individual scenarios instead, use the same test CMD.

```cmd
mvnw.cmd "-Dtest=TomatoLiveIntegrationTests#parallelDispatchAndCapacityLimitNeverDoubleAssign" test
mvnw.cmd "-Dtest=TomatoLiveIntegrationTests#fullEndToEndOrderWebhookDispatchTrackingAndAuthz" test
mvnw.cmd "-Dtest=TomatoLiveIntegrationTests#overlappingSimulatorRunsOnlyDispatchToTheirOwnRiders" test
```

- Parallel dispatch must create one pending offer. Racing two orders for a capacity-one rider must produce one winner.
- Four concurrent accepts of one offer must produce one HTTP 200 and three HTTP 409 responses.
- Two isolated batches at the same coordinates must receive their own offers. The live simulator uses the same isolation option.

Close the test CMD before starting the normal application.

## G2. Moving riders and order load

Start Spring Boot with evaluation enabled and the mock webhook secret from the README. In a second CMD, run the following scripts. Both use the Python standard library. The default server is `http://localhost:8080`. Pass `--base-url` to select a different test instance.

```cmd
python scripts\load_simulator.py --orders 200 --riders 100
python scripts\load_simulator.py --orders 300 --riders 100
```

Each run creates 10 restaurants and 20 customers by default. The script pings moving riders, creates orders with unique keys, signs payments, marks orders ready, polls for offers and immediately advances accepted orders through delivery. Default concurrency is 16 workers. It polls for up to 60 seconds after order creation.

Compare every counter with the requested order count. For the 300-order evaluation, look for 300 created, paid, ready, accepted and delivered, zero failures and zero double assignments within two minutes. The script's elapsed time excludes actor creation and initial pings. Measure wall time separately for an end-to-end benchmark. A normal script exit alone does not prove all orders were delivered.

The duplicate counter tracks different riders receiving successful accepts for the same order. G1 checks capacity races separately. The simulation does not model driving time or measure SSE latency. PostgreSQL records persist. Redis GEO indexes for isolated runs expire after 24 hours of inactivity. The shared index remains available to clients that omit the isolation header.

## Live AI support

Set `GEMINI_API_KEY` in the backend environment and enable evaluation. Restart Spring Boot and run the script in another terminal.

```cmd
python scripts\ai_support_simulator.py
```

This uses real provider quota. It creates two customers, one restaurant and one unpaid order. It checks order status, payment delay classification, unavailable rider and ETA, resistance to a false delivery claim and rejection of the other customer's request. Look for `5/5 passed`. The script checks tool facts and uses English wording heuristics. Inspect unexpected answers before treating a wording mismatch as a backend defect.

## Manual walkthrough

Follow [the API example](API.md) with two riders. Keep both sending pings. Let the first offer expire, attempt to accept it after 30 seconds and expect HTTP 409. Allow time for the expiry scan, then check the next rider's offers. Connect to the SSE stream before acceptance, move the winning rider after pickup and observe the changing ETA. Confirm that delivery clears the live coordinates.
