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
Build a Java 25 runtime image with a build-time AppCDS archive (`app-cds.jsa`), embedded SerialGC heap ceilings (`4m`–`24m`, `MaxNewSize=12m`), `-XX:+UseCompactObjectHeaders`, `-Djava.net.preferIPv4Stack=true`, overridable `JDK_JAVA_OPTIONS`, and `STOPSIGNAL SIGTERM`:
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

## External IP providers (`edgerouter`, `upnp`, `opendns`)
Select the primary external IP provider via `ip.provider` in `ddns.properties` (`upnp` by default for backward compatibility) and control OpenDNS fallback via `ip.provider.failover` (`true` by default):

### Ubiquiti EdgeRouter X SFP (EdgeOS)
Query the live WAN IPv4 directly over the LAN using the EdgeOS HTTPS login and `/ws/stats` WebSocket stream (no UPnP or SNMP required on the router):

1. Create a least-privilege read-only `operator` user on the EdgeRouter:
```text
configure
set system login user ddns authentication plaintext-password '<strong-password>'
set system login user ddns level operator
commit ; save
```
2. Fetch the router's SHA-256 TLS certificate fingerprint for pinning:
```bash
openssl s_client -connect 192.168.1.1:443 </dev/null 2>/dev/null \
  | openssl x509 -noout -fingerprint -sha256
```
3. Configure `ddns.properties` (use `eth5` for the SFP cage, `eth0` for copper port 0, `pppoe0` for PPPoE, or a VLAN like `eth0.201`):
```properties
ip.provider=edgerouter
ip.provider.failover=true
router.ip=192.168.1.1
router.port=443
router.username=ddns
router.password=<strong-password>
router.wan.interface=eth0
router.tls.sha256=<sha256-hex-fingerprint>
```
- If `router.tls.sha256` is omitted, system CA verification is enforced by default; set `router.tls.insecure=true` only if you explicitly opt in to unverified self-signed LAN certificates.
- Private RFC1918, CGNAT (`100.64.0.0/10`), link-local, and loopback addresses on the WAN interface (such as SFP-ONT management aliases or temporary cable-modem reboot leases) are ignored by default (`router.wan.allow.private=false`).

## Architecture notes
- Blocking IO (DNS, UPnP, HTTP, EdgeOS WSS) runs on a bounded `concurrent.BlockingExecutionContext` (max 4 daemon threads, `256 KiB` stacks).
- Compute/callback flow remains separate from blocking network calls.
- DNS lookups use a query-keyed cache with TTL expiry and thread-safe state.
- Application version resolves consistently across tests, JVM, and native modes via `Implementation-Version`, generated `/version.properties`, and `META-INF/MANIFEST.MF`.

## Performance & runtime notes
- Configuration loading is lazy and cached, file streams are closed safely via `Using.resource`, and `-Dddns.properties=<path>` overrides the default `ddns.properties` path when needed.
- Native (`2m` min, `16m` max, `8m` young gen) and JVM (`4m` min, `24m` max, `12m` young gen) SerialGC heap ceilings are tuned for low-memory embedded environments.
- EdgeRouter `/ws/stats` payloads are stream-parsed directly from a bounded `4 KiB`–`64 KiB` UTF-8 byte buffer using `jsoniter-scala-core` (`640 B` reader scratch buffers, zero intermediate JSON AST), and EdgeOS sessions are cached across 1-minute polls to avoid repeated PAM logins.
- HTTP clients use `HTTP/1.1` on the shared bounded `BlockingExecutionContext` executor to avoid duplicate thread pools and HTTP/2 HPACK table overhead.
- UPnP packet decoding reads only the received datagram length.
- Scheduled executor cancellation removes canceled tasks from the queue.

## Validation checklist
- Run `./docker-build-test.sh clean test`
- Validate Compose config: `docker compose config`
- Build & smoke-test JVM image: `docker build -f Dockerfile.jvm --tag ddns-jvm:latest . && docker run --rm ddns-jvm:latest --version`
- Build & smoke-test Native image: `docker build -f Dockerfile.native --tag ddns:latest . && docker run --rm ddns:latest --version`
- Smoke-run JVM and native `--once` commands with a bind-mounted `ddns.properties`
