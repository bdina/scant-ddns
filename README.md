# scant-ddns
A hardly sufficient Dynamic DNS updater

### Requirements
this project requires:
- `GraalVM Community JDK 25 Innovation 6 (25.6.5.1 / 25i6-25.0.5.1)` (native image builds) or `Java 25` (JVM mode)
- `Scala 3.10.1`
- `Gradle 9.3.1`
- `Docker` (recommended for repeatable validation)

## Regression tests
The test suite is deterministic and does not require live network access or a local `ddns.properties` file.
Run incremental tests in Docker using `graalvm-dev:latest` with a persistent Gradle cache volume (`scant-ddns-gradle-cache`):
```bash
./docker-build-test.sh              # Incremental test run
./docker-build-test.sh clean test   # Full clean test run (add -PtestReports=true for HTML/XML reports)
```

## Clean release verification
On a clean Git commit or tag, Gradle and Docker builds automatically resolve a clean version without a `.dirty` suffix. Both Dockerfiles warm Gradle plugins and dependencies in a dedicated cached layer before copying project sources and compiling offline. To fail fast if uncommitted or untracked changes are present:
```bash
./docker-build-test.sh verifyCleanVersion
docker build -f Dockerfile.jvm --build-arg REQUIRE_CLEAN_VERSION=true --tag ddns-jvm:latest .
docker build -f Dockerfile.native --build-arg REQUIRE_CLEAN_VERSION=true --tag ddns:latest .
```

## Build JVM image (dev & test)
Build a Java 25 runtime image with a build-time AppCDS archive (`app-cds.jsa`), aligned SerialGC heap ceilings (`4m`–`32m`, `MaxNewSize=16m`), `-XX:+UseCompactObjectHeaders`, `-Djava.net.preferIPv4Stack=true`, overridable `JDK_JAVA_OPTIONS`, and `STOPSIGNAL SIGTERM`:
```bash
docker build -f Dockerfile.jvm --tag ddns-jvm:latest .
```

Check version without mounting `ddns.properties`:
```bash
docker run --rm ddns-jvm:latest --version
```

Run one update cycle (non-daemon):
```bash
docker run --rm --network host \
  -v "$PWD/ddns.properties":/opt/ddns/ddns.properties:ro \
  ddns-jvm:latest --once
```

## Build native image (production)
Build a static musl (`1.2.6` + `zlib 1.2.13`) native executable on `scratch` using GraalVM CE `25.6.5.1` (`25i6-25.0.5.1`), bundling `/etc/ssl/certs/ca-certificates.crt` (`SSL_CERT_FILE`), `/usr/share/zoneinfo`, and `STOPSIGNAL SIGTERM` (`ddns.properties` is never baked into the image and must be bind-mounted at runtime):
```bash
docker build -f Dockerfile.native --tag ddns:latest .
```

Check version without mounting `ddns.properties`:
```bash
docker run --rm ddns:latest --version
```

Run one update cycle (non-daemon):
```bash
docker run --rm --network host \
  -v "$PWD/ddns.properties":/opt/ddns/ddns.properties:ro \
  ddns:latest --once
```

Run daemonized via Docker Compose (`-d` is the default `CMD`):
```bash
docker compose up -d
```

## Local jar/native build (without Docker)
1. Create the shadow jar:
```bash
gradle shadowJar
```
2. Build the native binary incrementally via Gradle:
```bash
gradle nativeImage
./build/ddns --version
```

## Architecture notes
- Blocking IO (DNS, UPnP, HTTP) runs on `concurrent.BlockingExecutionContext`.
- Compute/callback flow remains separate from blocking network calls.
- DNS lookups use a query-keyed cache with TTL expiry and thread-safe state.
- Application version resolves consistently across tests, JVM, and native modes via `Implementation-Version`, generated `/version.properties`, and `META-INF/MANIFEST.MF`.

## Performance & runtime notes
- Configuration loading is lazy and cached, file streams are closed safely via `Using.resource`, and `-Dddns.properties=<path>` overrides the default `ddns.properties` path when needed.
- Native and JVM runtimes align SerialGC heap limits (`4m` min, `32m` max, `16m` max young gen) well within the `64m` container memory ceiling.
- HTTP client uses `java.net.http.HttpClient` defaults rather than a fixed single-thread executor bottleneck.
- UPnP packet decoding reads only the received datagram length.
- Scheduled executor cancellation removes canceled tasks from the queue.

## Validation checklist
- Run `./docker-build-test.sh clean test`
- Validate Compose config: `docker compose config`
- Build & smoke-test JVM image: `docker build -f Dockerfile.jvm --tag ddns-jvm:latest . && docker run --rm ddns-jvm:latest --version`
- Build & smoke-test Native image: `docker build -f Dockerfile.native --tag ddns:latest . && docker run --rm ddns:latest --version`
- Smoke-run JVM and native `--once` commands with a bind-mounted `ddns.properties`
