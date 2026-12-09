# Rate-Limiting Reverse Proxy

A high-concurrency HTTP reverse proxy built with **Java 21 Virtual Threads** and **Spring Boot 4.2.0** (Spring Web MVC + JDK `RestClient`), featuring atomic **Redis + Lua** token-bucket rate limiting, load balancing, active health probing, 3-state circuit breakers, and live telemetry.

## Core Features

- **Distributed Atomic Rate Limiting**: High-priority `OncePerRequestFilter` (`RateLimitingFilter`) executes an atomic Redis Lua token-bucket script (`token_bucket.lua`) keyed by `X-API-Key` (falling back to `X-Forwarded-For` / client IP), returning standard `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `Retry-After` headers plus structured `429 Too Many Requests` JSON responses.
- **Automatic In-Memory Fallback**: `ResilientRateLimiter` transparently degrades to a lock-free/per-bucket `InMemoryTokenBucketRateLimiter` if Redis becomes unreachable, surfacing the active mode (`REDIS` vs. `IN_MEMORY_FALLBACK`) in `/admin/stats` and Micrometer gauges.
- **Load Balancing & Active Health Checks**: Supports `ROUND_ROBIN` and `LEAST_CONNECTIONS` strategies across healthy upstreams, backed by a scheduled `UpstreamHealthChecker` polling each node's `/health` endpoint.
- **Virtual-Thread-Safe Circuit Breakers**: Per-upstream 3-state Circuit Breakers (`CLOSED` → `OPEN` → `HALF_OPEN`) implemented with `ReentrantLock` to avoid Java 21 carrier-thread pinning.
- **Observability & Live Dashboard**: Micrometer counters, gauges, and latency percentiles (`proxy.requests.forwarded`, `proxy.requests.rate_limited`, `proxy.upstream.latency`, `proxy.circuit_breaker.state`), a JSON summary at `GET /admin/stats`, and a live polling UI at `/dashboard`.

## Architecture

```mermaid
flowchart LR
    Client["Client"] --> Filter["Rate Limiter Filter<br/>(OncePerRequestFilter)"]
    Filter -->|"Atomic Lua Script"| Redis[("Redis<br/>token_bucket.lua")]
    Filter -.->|"Fallback on Redis error"| Mem["In-Memory<br/>Token Bucket"]
    Filter -->|"429 Too Many Requests"| Client
    Filter -->|"Allowed"| Proxy["Load Balancer +<br/>Circuit Breaker"]
    Health["Active Health Checker<br/>(GET /health)"] -.->|"Updates Health"| Proxy
    Proxy -->|"Forward via RestClient"| Up1["Upstream 1<br/>(:8081)"]
    Proxy -->|"Forward via RestClient"| Up2["Upstream 2<br/>(:8082)"]
    Proxy -->|"Metrics"| Obs["Micrometer + /admin/stats<br/>+ /dashboard"]
```

## Tech Stack

- **Java 21** (Virtual Threads via `spring.threads.virtual.enabled=true`, `ReentrantLock`, JDK `HttpClient`)
- **Spring Boot 4.2.0** (Spring Web MVC, `RestClient`, Spring Data Redis, Spring Boot Actuator)
- **Redis & Lua** (atomic Token Bucket state & TTL management)
- **Micrometer** (counters, timers, and gauges exported via `/actuator/metrics` and `/admin/stats`)
- **Maven Wrapper** (`mvnw` / `mvnw.cmd`) & **k6** (local load and burst verification)

---

## Local Quick Start (No Docker)

### Prerequisites

- **Java 21 JDK**
- **Local Redis** running on `localhost:6379` (e.g., native `redis-server`, WSL Redis, or Memurai on Windows)
- **k6** (optional, for running benchmarks)

### 1. Start Local Redis

Ensure Redis is listening on `localhost:6379` and verify connectivity:

```bash
redis-server
# In another terminal, confirm it responds with PONG:
redis-cli ping
```

### 2. Launch Both Mock Upstream Instances

Start two single-file Java 21 virtual-thread mock upstreams in separate terminals (`tools/MockUpstream.java` serves `/health` and `/api/*` with optional `?delayMs=`):

```bash
# Terminal 1
java tools/MockUpstream.java 8081 upstream-1

# Terminal 2
java tools/MockUpstream.java 8082 upstream-2
```

### 3. Build and Run the Reverse Proxy JAR

**Linux / macOS:**

```bash
./mvnw clean package -DskipTests
java -jar target/Rate-Limiting-Reverse-Proxy-0.0.1-SNAPSHOT.jar
```

**Windows (PowerShell):**

```powershell
.\mvnw.cmd clean package -DskipTests
java -jar target\Rate-Limiting-Reverse-Proxy-0.0.1-SNAPSHOT.jar
```

The proxy listens on `http://localhost:8080` and routes `/api/**` across `http://localhost:8081` and `http://localhost:8082` (`capacity: 100`, `refill: 50/s` configured in `src/main/resources/application.yml`).

### 4. Open the Telemetry Dashboard

Open [http://localhost:8080/dashboard](http://localhost:8080/dashboard) in your browser to monitor live request throughput, `429` rejections, p95 latency, rate-limiter mode, upstream health, and circuit breaker states (polls `/admin/stats` every 2 seconds).

### 5. Sample `curl` Commands

**Send a proxied request and inspect rate-limit headers:**

```bash
curl -i -H "X-API-Key: demo-client" "http://localhost:8080/api/echo?delayMs=25"
```

**Verify load balancing across `upstream-1` and `upstream-2`:**

```bash
curl -s -H "X-API-Key: demo-client" "http://localhost:8080/api/echo"
curl -s -H "X-API-Key: demo-client" "http://localhost:8080/api/echo"
```

**Trigger `429 Too Many Requests` burst enforcement:**

```bash
for i in $(seq 1 110); do
  curl -s -o /dev/null -w "%{http_code}\n" -H "X-API-Key: burst-demo" "http://localhost:8080/api/echo"
done | sort | uniq -c
```

**Inspect live gateway telemetry JSON & Actuator metrics:**

```bash
curl -s http://localhost:8080/admin/stats
curl -s http://localhost:8080/actuator/metrics/proxy.requests.forwarded
```

---

## Performance Benchmarks (Platform Threads vs. Virtual Threads)

The `benchmarks/` directory contains two reproducible `k6` scripts:

- `benchmarks/load-test.js`: Ramps up to **200 concurrent VUs** for **30 seconds** against `http://localhost:8080/api/echo?delayMs=50`, sending a unique `X-API-Key` per VU/iteration (`k6-load-${__VU}-${__ITER}`) to measure pure proxy throughput and tail latency without tripping per-client `429` limits.
- `benchmarks/ratelimit-burst.js`: Fires **300 concurrent requests** across **20 VUs** using a single shared `X-API-Key` to verify strict `429 Too Many Requests` enforcement, `X-RateLimit-Limit`/`X-RateLimit-Remaining`/`Retry-After` headers, and JSON error payloads.

### Results Comparison

| Metric | Platform Threads (`virtual.enabled=false`) | Virtual Threads (`virtual.enabled=true`) |
| --- | --- | --- |
| **Throughput (req/s)** | `[TODO: paste k6 output]` | `[TODO: paste k6 output]` |
| **Median Latency (p50)** | `[TODO: paste k6 output]` | `[TODO: paste k6 output]` |
| **p95 Latency** | `[TODO: paste k6 output]` | `[TODO: paste k6 output]` |
| **p99 Latency** | `[TODO: paste k6 output]` | `[TODO: paste k6 output]` |
| **Error Rate (`http_req_failed`)** | `[TODO: paste k6 output]` | `[TODO: paste k6 output]` |

### Reproducing Both Benchmark Runs Locally

Ensure local Redis and both `MockUpstream.java` instances (`8081` and `8082`) are running, and build the JAR once with `./mvnw clean package -DskipTests` (or `.\mvnw.cmd clean package -DskipTests`).

#### Run 1: Platform Threads Baseline

Start the proxy with Virtual Threads disabled:

```bash
java -jar target/Rate-Limiting-Reverse-Proxy-0.0.1-SNAPSHOT.jar --spring.threads.virtual.enabled=false
```

In a separate terminal, run the sustained load test:

```bash
k6 run benchmarks/load-test.js
```

Stop the proxy (`Ctrl+C`) once finished.

#### Run 2: Java 21 Virtual Threads

Start the proxy with Virtual Threads enabled:

```bash
java -jar target/Rate-Limiting-Reverse-Proxy-0.0.1-SNAPSHOT.jar --spring.threads.virtual.enabled=true
```

In a separate terminal, run the sustained load test and the concurrent burst verification:

```bash
k6 run benchmarks/load-test.js
k6 run benchmarks/ratelimit-burst.js
```

---

## Running Tests

Tests mock Redis so the full suite passes even if local Redis is stopped:

```bash
# Linux / macOS
./mvnw test

# Windows (PowerShell)
.\mvnw.cmd test
```
