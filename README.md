# mideakt

[![build](https://github.com/hafacc/mideakt/actions/workflows/build.yml/badge.svg)](https://github.com/hafacc/mideakt/actions/workflows/build.yml)
[![jitpack](https://jitpack.io/v/hafacc/mideakt.svg)](https://jitpack.io/#hafacc/mideakt)

Native Kotlin library for **local** control of Midea (and rebranded) WiFi air
conditioners over the LAN — no cloud after a one-time key fetch.
This is a Kotlin port of the [msmart-ng](https://github.com/mill1000/midea-msmart).

Pure JVM (`java.net` sockets, `javax.crypto`), so it runs on plain JVM and on
Android (see [Android](#android)). The only dependency is
[kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization), used to
parse the cloud's JSON.

## Features

- **Discovery** of devices on the LAN (UDP broadcast, plus probes to given addresses for modules that ignore broadcasts).
- **Cloud key fetch** (Midea's SmartHome cloud, the MSmartHome app's backend)
  to obtain a device's token/key once, with the account the device is
  registered to.
- **Setup**: discover → fetch key → verify → credentials.
- **Local control**: power, mode, temperature, fan, eco/turbo/swing, display
  toggle; reads full state. Persistent connection.

Older version-2 devices use an unauthenticated (`0x5A5A`) protocol: they skip
the cloud key fetch and are verified with a local query instead.

Calls are **blocking** — run them off the main thread (e.g. `Dispatchers.IO`).

## Installation

Available from [JitPack](https://jitpack.io/#hafacc/mideakt). Add the repository,
then the dependency:

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.hafacc:mideakt:latest.release")
}
```

<details>
<summary>Maven</summary>

```xml
<repositories>
  <repository>
    <id>jitpack.io</id>
    <url>https://jitpack.io</url>
  </repository>
</repositories>

<dependency>
  <groupId>com.github.hafacc</groupId>
  <artifactId>mideakt</artifactId>
  <version>RELEASE</version>
</dependency>
```
</details>

## Usage

```kotlin
// One-time setup (touches the cloud once), with the Midea (MSmartHome) account
// the devices are registered to — the cloud only issues keys for its own devices:
val credentials = Setup.run("you@example.com", "pw").first()

// All local from here — store the credentials and reuse:
val client = MideaClient(credentials)
val state = client.refresh()
println("${state.targetTemperature} ${state.mode}")  // e.g. 22.0 COOL

client.update { set ->
    set.powerOn = true
    set.targetTemperature = 22.0
    set.mode = OperationalMode.COOL
}
```

The AC can keep reporting its old state for a while after a change, so a second `update`
soon after can undo the first. Put changes made close together in one `update`.

Setup throws `CloudLoginException` when the cloud rejects the email or password,
and `NotInAccountException` when the AC isn't registered to that account, so an
app can tell the two apart. When no device can be set up, the error's `failures`
list each device with the reason it failed. Version-2 devices need no cloud key,
so a home with only those can call `Setup.run()` with no account.

Opening a connection waits up to 6 seconds, and so does each read from the AC. Both can be
changed, and 0 waits forever:

```kotlin
val client = MideaClient(credentials, connectTimeoutMs = 3_000, readTimeoutMs = 5_000)
```

When an open connection drops, a client reconnects and sends again, once. When it can't
connect, including that reconnect, it throws at once and leaves trying again to your app,
which knows how long it can wait. Wait 1 second and try again, then 2 seconds; quicker
attempts may keep the AC busy:

```kotlin
import io.hafa.mideakt.ACState
import io.hafa.mideakt.MideaClient
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

fun refreshWithRetries(client: MideaClient): ACState {
    for (waitMs in listOf(1_000L, 2_000L)) {
        try {
            return client.refresh()
        } catch (e: IOException) {
            // a timeout is an InterruptedIOException too, but is worth retrying
            if (e is InterruptedIOException && e !is SocketTimeoutException) throw e
            Thread.sleep(waitMs)
        }
    }
    return client.refresh()
}
```

- Try again only after a `java.io.IOException`, timeouts included. Don't after an
  interruption, a rejected key (`HandshakeRejectedException`) or any other
  `io.hafa.mideakt.ProtocolException`. That one isn't an `IOException`, unlike
  `java.net.ProtocolException`, so check which one you import.
- An `update` that sets absolute values is safe to repeat. The change may have been applied
  even though the call threw, so call `refresh()` before repeating a relative one, such as
  `set.targetTemperature += 1`.
- `toggleDisplay` is never sent twice, though it still reconnects once if the AC closed the
  connection before it was sent. If it throws, call `refresh()` and check
  `displayOn` before toggling again.
- The AC can keep reporting its old state for a while, so don't repeat a toggle or a relative
  `update` on the first reading; wait and check again.
- An app with little time in total should lower `connectTimeoutMs` and `readTimeoutMs`, to
  leave room for another try.
- If it still fails, the AC may have a new address. Run `Discovery.discover()`, find the
  device with the same `id`, and make a new client with its `ip`.

A new connection waits until a second has passed since this process last closed one to the
same AC, which can take that long to accept another. One second is an unmeasured default.
Raise it for an AC that takes longer, or pass 0 to never wait; `Setup.run` and
`Setup.credentials` take it too. It doesn't replace the waits above: an attempt
to connect that timed out counts as a close, but a refused one doesn't, and neither do
another process's connections, such as a separate widget's.

```kotlin
val client = MideaClient(credentials, reconnectDelayMs = 2_000)
```

### Manual setup

`Setup.run` is the high-level path. To find devices that ignore broadcasts, discover
them yourself and pass them in:

```kotlin
val devices = Discovery.discover(unicastTargets = subnetHosts)
val credentials = Setup.run("you@example.com", "pw", devices)
```

The same steps are exposed individually if you want to drive setup yourself —
discover, fetch the key from the cloud, then connect:

```kotlin
val cloud = SmartHomeCloud("you@example.com", "pw")    // the device owner's account
val session = cloud.login()                            // CloudLoginException on a bad login
val device = Discovery.discover().first()              // a DiscoveredDevice on the LAN

// Fetches the device's key and returns the pair the device accepts; throws
// DeviceNotInAccountException for a device that isn't registered to this account.
val credentials = Setup.credentials(device, session)
println(MideaClient(credentials).refresh().mode)
```

## Android

Requires **minSdk 26** (Android 8.0): the protocol timestamp uses `java.time`,
which on older API levels needs
[core-library desugaring](https://developer.android.com/studio/write/java8-support-table).
API 26 covers essentially all active devices, so this is rarely a real
constraint. Receiving UDP discovery replies may also require a
`WifiManager.MulticastLock` on some devices.

Discovery and the device connection must go over Wi-Fi, but when mobile data is
the default network Android sends them there. Pass the Wi-Fi `Network` to both;
the cloud requests stay on the default network:

```kotlin
val devices = Discovery.discover(bindSocket = wifi::bindSocket)
val credentials = Setup.run("you@example.com", "pw", devices, wifi.socketFactory)
val client = MideaClient(credentials.first(), socketFactory = wifi.socketFactory)
```

## Design notes

### Post-authentication warm-up

A freshly authenticated device drops or ignores queries sent in the first moment
after the handshake. We send one throwaway `getState` probe and proceed the
instant its reply begins arriving, bounded by a ~1.2s ceiling — a fast unit
answers in a fraction of a second. `getState` is idempotent, so the probe is
harmless.

If a device answers *slower* than the ceiling, its probe reply is left queued;
before every call we drain any such buffered frames, so a slow probe reply is
discarded rather than mistaken for the next call's response. The only unclosable
residual is a probe reply still in flight during that drain — the protocol has no
request/reply correlation id to fully close it — but the next call self-corrects.

### Retried updates

When the connection drops during an `update`, the first attempt may have reached
the device and lost only its reply. The one retry therefore resends the state already
worked out rather than running the change on the new state, which would apply a
relative change twice.

### Reconnect delay

The AC takes one connection at a time and frees it some time after it closes, so a
connection opened too soon can be refused, dropped or left unanswered. Any connection may
closely follow an earlier one: a reconnect after a drop or an expired session, setup's
second key, or a client the app just rebuilt. So the time of the last close is kept per
host and port for the whole process, and every new connection waits out what remains of
`reconnectDelayMs`. The wait comes before the connect timeout starts. An attempt that
timed out counts as a close, because the AC may have accepted it anyway. One that was
refused or failed some other way doesn't. Another process, such as a widget's if it runs
separately, isn't covered.

### Retried connections

Opening a connection is tried once, because only the app knows how long it can wait: a
widget may have a few seconds, a background job minutes. An open connection that drops is
different: devices close idle ones, so the client reconnects and sends again once. If that
reconnect fails, its error is thrown. `toggleDisplay` is never sent twice, since a second
toggle would undo the first. So each call first checks, with a read of about a millisecond,
whether the AC has closed the connection: a toggle then reconnects before anything is
sent. Setup follows the same rule: a key check that can't connect isn't retried, and the
app can run setup again.

### Concurrency

`MideaClient` owns one stateful connection, so interleaving calls would corrupt
the stream. It deliberately does not serialize internally: a blocking lock would
block a thread mid-round-trip (wrong for coroutine callers), and a suspending
`Mutex` would pull in a coroutines dependency. Instead it fails fast (an
`AtomicBoolean` guard that throws on concurrent entry); correct callers that
already serialize never trip it.

### Token endianness

The cloud stores a device's token/key under a *udpid* derived from its device id.
The official app computed that udpid using a particular byte order of the id when
it registered the device, and that order varies across firmware/app versions.
Nothing in the device's discovery reply or the cloud API reports which order was
used, so it can't be computed or detected locally — the only signal is the cloud
itself, and it may answer for both with different pairs. So `Setup.credentials`
fetches the pair under each order and keeps the one the device itself accepts.

### Device ids and JSON

Device ids arrive as raw bytes from UDP discovery (6 bytes, ≤ 2^48), never from
JSON, and the cloud JSON carries only strings — so the JSON number representation
never affects them.

### Cross-validation

`src/test/resources/vectors.json` was generated from the canonical Python
reference ([msmart-ng](https://github.com/mill1000/midea-msmart)); the tests assert
mideakt's framing, CRC, command encodings, and state parsing match it.
