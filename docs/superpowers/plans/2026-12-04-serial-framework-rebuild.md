# Serial Framework Rebuild Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Delete the old `com.ok.serialport` engine and replace it with the architecture in `docs/serial-port-framework-architecture.md`, keeping the root package `com.ok.serialport`.

**Architecture:** `SerialClient` is a thread-safe façade. `SessionEngine` is the only mutator of connection state, the send queue, the inflight table, deadlines, the ACK gate, and the send gate. Reader, Writer, and ConnectionWorker threads only post events. User listeners run on a single callback thread. Decoders, matching, and deadlines are pure and unit-tested. JNI (`jni/SerialPort`, `cpp/SerialPort.c`) stays as the device transport and gains non-blocking `poll` read/write so a blocked `read`/`write` cannot pin shutdown.

**Tech Stack:** Kotlin 1.9, Android library (minSdk 21, compileSdk 34), JUnit 4 on the JVM, existing JNI serial port, `CompletableFuture`, kotlinx-coroutines.

## Global Constraints

- Root package is `com.ok.serialport`. Map the doc's `com.ok.serialport.core.*` layout directly under that root (no extra `.core` segment).
- Do not keep old public types (`OkSerialPort`, `Request`, `ResponseProcess`, interceptors, stick-packet handlers).
- Language is Kotlin. Public API, threading, and lifecycle follow the architecture document.
- `SerialRequest`, `SerialResponse`, `Frame`, and `LogEvent` are ordinary classes with content `equals`/`hashCode` and defensive `ByteArray` copies.
- EngineLoop is the only writer of mutable session state. Listener callbacks never run on it.
- `sendBlocking` / `sendSuspend` / `sendAll` / `connectBlocking` / `close` on the engine thread or the callback thread throw `ConfigurationException`.
- Configuration errors throw `ConfigurationException` on the caller thread. Queue-full and not-connected fail asynchronously.
- `expectedResponses == 0` completes on write success and must not carry an effective ACK config.
- `expectedResponses >= 1` requires a request-level or global `MatchRule`.
- ACK + `waitDataAfterAck == false` requires `expectedResponses == 1`.
- ACK-enabled sessions require a `ControlTokenAware` decoder (`ControlTokenDecoder`).
- Non-blocking retries enter the send queue at the head. Exclusive retries stay on the send gate and are written again directly.
- ACK gate is held from write handoff until the request is terminal, including ACK retries. Default `ackConcurrency` is 1. When the gate is full, ACK requests are skipped and non-ACK requests may pass.
- `sendIntervalMs` default is 0. `maxPendingRequests` default is 100. `maxFrameSize` default is 65536. `ioErrorThreshold` default is 10.
- `ReconnectPolicy.initialDelayMs >= 500`. `delayFor(attempt)` starts at attempt 1: `initialDelayMs * backoffFactor^(attempt-1)`, capped at `maxDelayMs`. `maxAttempts <= 0` means unlimited.
- Deadlines use an injectable nano clock (`System.nanoTime` in production). Each engine turn handles at most 64 events, then always expires deadlines.
- `disconnect()` ends the session in `CLOSED` and allows `connect()` again. `close()` is terminal: later `connect`/`send` throw `ClosedException`; `cancel` completes exceptionally with `ClosedException`.
- Do not commit. Do not edit `docs/serial-port-framework-architecture.md`.
- Keep JNI, `ByteUtils`, Gradle, the architecture doc, and the demo module. Update the demo only so it compiles against the new API. Delete demo interceptors (interceptors are a non-goal and nothing may reference the deleted types).

## File map

Delete:

- `ok-serialport/src/main/java/com/ok/serialport/OkSerialPort.kt`
- `ok-serialport/src/main/java/com/ok/serialport/data/`
- `ok-serialport/src/main/java/com/ok/serialport/stick/`
- `ok-serialport/src/main/java/com/ok/serialport/stats/`
- `ok-serialport/src/main/java/com/ok/serialport/listener/`
- `ok-serialport/src/main/java/com/ok/serialport/exception/`
- `ok-serialport/src/main/java/com/ok/serialport/interceptor/`
- `ok-serialport/src/main/java/com/ok/serialport/utils/SerialLogger.kt`
- `ok-serialport/src/test/java/com/ok/serialport/` (old tests)
- `app/src/main/java/com/ok/serialport/demo/interceptor/`

Keep and adapt:

- `ok-serialport/src/main/java/com/ok/serialport/jni/**` (drop the old logger dependency; add `readPoll` / `writePoll`)
- `ok-serialport/src/main/cpp/SerialPort.c` (`VMIN=0`, `VTIME=0`, `O_NONBLOCK`, `poll` read/write)
- `ok-serialport/src/main/java/com/ok/serialport/utils/ByteUtils.kt`
- `ok-serialport/src/main/AndroidManifest.xml`, Gradle files, `docs/serial-port-framework-architecture.md`

Create under `ok-serialport/src/main/java/com/ok/serialport/`:

- `SerialClient.kt` — façade + `Builder`
- `config/SerialConfig.kt`, `ReconnectPolicy.kt`, `ReadIdleAction.kt`, `Parity.kt`, `AckNakConfig.kt`
- `transport/Transport.kt`, `NativeTransport.kt`, `DeviceInfo.kt`
- `connection/ConnectionManager.kt`, `ConnectionState.kt`, `ConnectionListener.kt`
- `engine/SessionEngine.kt`, `EngineCommand.kt`, `SendQueue.kt`, `Writer.kt`, `Reader.kt`, `InflightTable.kt`, `DeadlineQueue.kt`, `RequestContext.kt`, `NanoClock.kt`
- `frame/FrameDecoder.kt`, `FrameKind.kt`, `OverflowPolicy.kt`, `ControlTokenDecoder.kt`, `RawChunkDecoder.kt`, `FixedLengthDecoder.kt`, `LengthFieldDecoder.kt`, `DelimiterDecoder.kt`
- `ack/AckNakHandler.kt`
- `match/MatchRule.kt`, `FrameFilter.kt`, `MatchEngine.kt`
- `listener/TrafficListener.kt`, `DataListener.kt`, `UnmatchedFrameListener.kt`, `ListenerHandle.kt`, `CallbackDispatcher.kt`, `ResponseListener.kt`
- `stats/StatsCollector.kt`, `SerialStats.kt`
- `log/SerialLogger.kt`, `LogEvent.kt`, `LogCategory.kt`
- `error/SerialException.kt`, `ErrorCode.kt`, `TimeoutPhase.kt`

Tests under `ok-serialport/src/test/java/com/ok/serialport/`:

- `frame/FrameDecoderTest.kt`
- `engine/DeadlineQueueTest.kt`
- `match/MatchEngineTest.kt`
- `engine/SessionEngineTest.kt`
- `FakeTransport.kt`, `ManualClock.kt`

---

### Task 1: Delete the old engine

**Files:**
- Delete: directories listed above
- Modify: `ok-serialport/src/main/java/com/ok/serialport/jni/SerialPort.kt` so it no longer references `utils.SerialLogger`

**Interfaces:**
- Consumes: nothing
- Produces: a tree with JNI + `ByteUtils` only, ready for the new packages

- [ ] **Step 1: Delete old Kotlin framework sources and old unit tests**
- [ ] **Step 2: Point `SerialPort` logging at a `(String) -> Unit` defaulting to no-op**
- [ ] **Step 3: Confirm old types are gone**

Run: `rg -n "class OkSerialPort|class Request|AbsStickPacketHandle" ok-serialport/src --glob "*.kt"`
Expected: no matches

---

### Task 2: Error model, config, frames, matching, deadlines

**Files:**
- Create: `error/*`, `config/*`, `frame/*`, `ack/AckNakHandler.kt`, `match/*`, `engine/DeadlineQueue.kt`, `log/*`, `listener` types, `stats/SerialStats.kt`
- Test: `frame/FrameDecoderTest.kt`, `engine/DeadlineQueueTest.kt`, `match/MatchEngineTest.kt`

**Interfaces:**
- Consumes: nothing
- Produces:
  - `ErrorCode`, `TimeoutPhase`, `SerialException` and the subclasses in architecture §16
  - `Parity`, `ReadIdleAction`, `ReconnectPolicy.delayFor(attempt: Int): Long`, `AckNakConfig`, `SerialConfig`
  - `FrameDecoder.feed(chunk, offset, length): List<Frame>`, `reset()`
  - `ControlTokenAware.arm(ackTokens, nakTokens)`, `disarm()`
  - `FrameKind`, `Frame`, `OverflowPolicy`
  - `MatchRule.matches(request, frame): Boolean`, `FrameFilter.matches(frame): Boolean`
  - `MatchEngine.match(frame, candidates, defaultRule): RequestContext?` — first hit; request rule before global rule
  - `DeadlineQueue.schedule(atNanos, requestId, kind): Long`, `cancel(handle)`, `nearestRemainingNanos(now): Long`, `pollExpired(now): List<ExpiredDeadline>`
  - `DeadlineKind`: `RESPONSE`, `ACK`, `DATA`, `RETRY`, `RECONNECT`, `SEND_INTERVAL`
  - `AckAction.Complete`, `AckAction.AwaitData`, `NakAction.Retry`, `NakAction.Fail`
  - `SerialStats` fields exactly as §15.2

- [ ] **Step 1: Write decoder, deadline, and match tests**

Cover: fixed-length half/sticky/multi frames; delimiter split across chunks; length-field big and little endian; overflow `RESET`; control token unarmed `0x06` kept as data; armed ACK+data in one `feed`; longest token wins over its prefix; multi-byte token split across feeds; deadline order, cancel, and refresh; request rule beats global rule; first inflight hit consumes the frame.

- [ ] **Step 2: Run tests, expect compile failure**

Run: `gradlew.bat :ok-serialport:testDebugUnitTest --tests com.ok.serialport.frame.FrameDecoderTest --tests com.ok.serialport.engine.DeadlineQueueTest --tests com.ok.serialport.match.MatchEngineTest`
Expected: FAIL (types missing)

- [ ] **Step 3: Implement the types and pure logic**
- [ ] **Step 4: Re-run the three test classes**

Expected: PASS

`ControlTokenDecoder` snapshots `armed` and the token lists at `feed` entry. Unarmed bytes go straight to the inner decoder. Armed matching tries the longest token, NAK winning a length tie. A strict prefix waits. A diverging prefix increments an internal mismatch count, discards that prefix, and continues. `disarm()` pushes any leftover control bytes into the inner decoder; `takeResidue()` returns those frames. `reset()` clears both buffers and disarms.

`LengthFieldDecoder` frame size is `lengthValue + lengthAdjust` when `lengthIncludesHeader` is true, otherwise `lengthFieldOffset + lengthFieldSize + lengthValue + lengthAdjust`. `SKIP_ONE` drops one byte. `FAIL` throws `FrameOverflowException`. `RESET` clears the buffer.

---

### Task 3: Transport, queues, callbacks, engine, client

**Files:**
- Create: `transport/*`, `engine/SessionEngine.kt` and the queue/IO types, `connection/*`, `SerialClient.kt`, `stats/StatsCollector.kt`, `listener/CallbackDispatcher.kt`
- Modify: `SerialPort.kt`, `SerialPort.c`, `SerialPort.h`, `ok-serialport/build.gradle.kts`
- Test: `engine/SessionEngineTest.kt`, `FakeTransport.kt`, `ManualClock.kt`

**Interfaces:**
- Consumes: Task 2 types
- Produces:
  - `Transport.open(config): DeviceInfo`, `close()`, `read(buffer, timeoutMs): Int` (`>0` data, `0` timeout, `-1` EOF), `write(data, timeoutMs)`
  - `SerialClient` methods in §6.1, including `suspend sendSuspend` and `suspend sendAll`
  - `SerialRequest.Builder` in §6.2
  - `internal fun SerialClient.advanceClock(toNanos: Long): CompletableFuture<Unit>` for tests
  - `ConnectionState` enum in §7.1

- [ ] **Step 1: Write engine tests against `FakeTransport` and `ManualClock`**

Assertions:

- one write, one matching frame, one `onResponse`, one `onComplete`
- `expectedResponses = 3` completes only when the third frame arrives; `sendAll` returns three items in sequence order
- `expectedResponses = 0` completes on `WriteCompleted` with no match rule
- missing match rule throws `ConfigurationException` before enqueue
- `expectedResponses = 0` plus ACK config throws `ConfigurationException`
- `waitDataAfterAck = false` plus `expectedResponses = 2` throws `ConfigurationException`
- not connected fails asynchronously with `NotConnectedException` (`IDLE`)
- queue full (`maxPendingRequests = 1` while a write is blocked) fails with `QueueFullException` and does not throw from `send`
- exclusive request does not pass a queued request ahead of it; once written, a following request stays queued until the exclusive request completes; a previous request's late response does not hold the send gate
- two ACK requests: the second is not written while the first is `WAITING_ACK`; a non-ACK request behind them is written
- ACK then data in one injected chunk: `waitDataAfterAck = true` completes with the data frame, not the ACK byte; ACK retries do not release the gate
- unarmed payload containing `0x06` is delivered as data
- data-phase timeout with `receivedCount == 0` rewrites once, then fails `RequestTimeoutException(DATA)`; a partial multi-response timeout does not retry
- cancel while the write is blocked ends `CANCELLED`; the later `WriteCompleted` does not complete the request
- `disconnect()` fails queued work and `connect()` works again; `close()` makes `connect` and `send` throw `ClosedException`
- blocked write does not stop an inbound frame for an already waiting request from completing
- `stats(false)` returns a zero snapshot; `stats(true)` increments `requestsSent` / `successCount`

- [ ] **Step 2: Run `SessionEngineTest` and expect failure**
- [ ] **Step 3: Implement engine, client, JNI poll, Gradle test options**

Engine loop:

```kotlin
while (running) {
    var handled = 0
    while (handled < 64) {
        val event = events.poll() ?: break
        handle(event)
        handled++
    }
    expireDeadlines()
    if (handled == 0) {
        val wait = deadlines.nearestRemainingNanos(clock.nanoTime())
        events.poll(wait, TimeUnit.NANOSECONDS)?.let(::handle)
        expireDeadlines()
    }
}
```

`SendQueue.offer` admits only when `admittedCount < maxPending`. `requeueHead` does not admit again. `pollNext` returns the first request for which the predicate is true and leaves skipped ACK requests in place.

Writer slot depth is 1. `offer` failure or a successful handoff sets `writeBlocked`. `WriteCompleted` / `WriteFailed` clear it. Response deadlines start at `writtenAtNanos` from `WriteCompleted`.

Frames that match an existing `WAITING_DATA` or `WAITING_ACK` request are delivered immediately. Frames that match nobody while a `SENDING` request still expects a response are held on that request and replayed, in order, after `WriteCompleted` moves it to `WAITING_ACK` or `WAITING_DATA`.

`close()` sets a permanent flag, fails requests with `ClosedException`, stops Reader and Writer via `AtomicBoolean` (not via the event queue), joins them off the engine thread, then asks `ConnectionManager` to close the fd.

Native `open` sets `VMIN=0`, `VTIME=0`, and `O_NONBLOCK`. `readPoll` / `writePoll` use `poll`.

Enable `testOptions.unitTests.isReturnDefaultValues` and core library desugaring so `CompletableFuture` is valid for minSdk 21.

- [ ] **Step 4: Re-run unit tests**

Run: `gradlew.bat :ok-serialport:testDebugUnitTest`
Expected: PASS

---

### Task 4: Demo compiles against the new client

**Files:**
- Modify: `app/src/main/java/com/ok/serialport/demo/MainActivity.kt`
- Delete: `app/src/main/java/com/ok/serialport/demo/interceptor/RequestInterceptor.kt`, `ResponseInterceptor.kt`

**Interfaces:**
- Consumes: `SerialClient`, `SerialRequest`, `RawChunkDecoder`, `AckNakConfig`, `TrafficListener`, `ConnectionListener`
- Produces: an app module that type-checks. Plain send uses `expectedResponses = 0`. Buttons that wait for a frame keep a request-level match rule. ACK buttons use token `0x06` / `0x15` and `ControlTokenDecoder(RawChunkDecoder())` is not required for the default session; ACK buttons build a client only if the session decoder is `ControlTokenAware`. The open path installs `ControlTokenDecoder(RawChunkDecoder())` so ACK buttons work.

- [ ] **Step 1: Retarget MainActivity and delete interceptor sources**
- [ ] **Step 2: Compile the app**

Run: `gradlew.bat :app:compileDebugKotlin :ok-serialport:testDebugUnitTest`
Expected: PASS

---

### Task 5: Full module unit tests

- [ ] **Step 1: Run the library unit tests once more after the demo compile**

Run: `gradlew.bat :ok-serialport:testDebugUnitTest`
Expected: PASS

Do not commit.

## Spec coverage check

| Architecture section | Task |
|---|---|
| §4–§6 public API, packages under `com.ok.serialport` | Task 2–3 |
| §5 threads, write slot, close order, callback isolation | Task 3 |
| §7 connection state, reconnect, generation, cleanup | Task 3 |
| §8 decoders and arm/disarm | Task 2 |
| §9 send queue and request state machine | Task 3 |
| §10 match order, multi-response, passive listeners | Task 2–3 |
| §11 ACK/NAK and ACK gate | Task 3 |
| §12 deadlines, retry, cancel | Task 2–3 |
| §13 exclusive send gate | Task 3 |
| §14 blocking, suspend, sendAll | Task 3 |
| §15 log + stats snapshot | Task 2–3 |
| §16 errors | Task 2 |
| §18.1–§18.2 automated tests | Task 2–3 |
| §18.3 device matrix | Not run (no device in this session) |
| §19.1 JNI reuse + VMIN/poll | Task 1 and 3 |
| §19.3 demo migration | Compile-only adaptation in Task 4; interceptors removed |
| §20 future work (USB, Flow, priority send) | Not implemented |
