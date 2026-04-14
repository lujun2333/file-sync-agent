# file-sync-agent

A Java 8 file sync agent using a custom TCP protocol.

The project now only supports TCP transport. It does not depend on `rsync`, `ssh`, or `sshpass`.

## Modes

- `client`: watches a local directory and pushes stable files to one or more TCP receivers
- `server`: accepts uploaded files, writes to temporary files, verifies checksums, and atomically moves them into place

## Features

- Recursive directory watch
- Optional startup scan of existing files
- Stable-window delay before transfer
- Parallel transfer to multiple targets
- Token-based authentication
- SHA-256 checksum verification
- Duplicate file preflight check to skip already-synced files before uploading payload
- Temporary-file writes followed by atomic replace
- Configurable client retries with backoff
- Persistent local retry queue for failed files
- Periodic heartbeat requests to detect receiver availability
- Offline/online target state based on consecutive heartbeat or transfer failures
- Tunable socket/file buffers and digest cache for better throughput
- Console and file logging

## Requirements

- Linux
- JDK 8
- Maven 3.6+

## Build

```bash
mvn clean package
```

Artifact:

```bash
target/file-sync-agent-1.0-SNAPSHOT.jar
```

Runtime dependencies are copied to:

```bash
target/lib
```

Deployable app directory:

```bash
target/app
```

Deployable archive:

```bash
target/file-sync-agent-1.0-SNAPSHOT.zip
```

Layout:

```text
target/app/
  bin/
  conf/
  lib/
  logs/
  run/
  README.md
```

## Client Config

Copy the sample:

```bash
cp sync-agent.properties.example sync-agent.properties
```

```properties
app.mode=client
source.dir=/data/source
targets=node1,node2
stability.window.ms=5000
copy.threads=4
initial.sync=true
file.suffixes=*.txt
retry.queue.dir=.retry-queue
retry.queue.interval.ms=10000
heartbeat.interval.ms=30000
heartbeat.failure.threshold=3
transfer.buffer.kb=64
socket.buffer.kb=256
digest.cache.size=1024

target.node1.host=10.10.1.11
target.node1.port=9000
target.node1.token=replace-with-real-token-1
target.node1.remote.dir=/data/target
target.node1.connect.timeout.seconds=10
target.node1.max.retries=3
target.node1.retry.backoff.ms=1000

target.node2.host=10.10.1.12
target.node2.port=9000
target.node2.token=replace-with-real-token-2
target.node2.remote.dir=/data/target
target.node2.connect.timeout.seconds=10
target.node2.max.retries=3
target.node2.retry.backoff.ms=1000
```

Fields:

- `source.dir`: local source directory
- `targets`: comma-separated target names
- `stability.window.ms`: delay before sending a changed file
- `copy.threads`: number of worker threads
- `initial.sync`: whether to scan existing files on startup
- `file.suffixes`: optional comma-separated suffix filter such as `*.txt,*.csv`; if omitted, all files are sent
- `retry.queue.dir`: local persistent retry queue directory
- `retry.queue.interval.ms`: how often the client scans and replays queued failures
- `heartbeat.interval.ms`: how often the client sends heartbeat requests; set `0` to disable
- `heartbeat.failure.threshold`: mark a target offline after this many consecutive heartbeat or transfer failures
- `transfer.buffer.kb`: client file read/write buffer size in KB
- `socket.buffer.kb`: client socket send/receive buffer size in KB
- `digest.cache.size`: number of unchanged file digests cached in memory to avoid repeated SHA-256 recalculation
- `target.<name>.host`: receiver host
- `target.<name>.port`: receiver port
- `target.<name>.token`: shared auth token
- `target.<name>.remote.dir`: relative directory under the receiver storage root
- `target.<name>.connect.timeout.seconds`: connect and read timeout
- `target.<name>.max.retries`: retry count after the first failure
- `target.<name>.retry.backoff.ms`: sleep time between retries

## Server Config

Copy the sample:

```bash
cp sync-receiver.properties.example sync-receiver.properties
```

```properties
app.mode=server
server.bind.host=0.0.0.0
server.port=9000
server.token=replace-with-real-token
server.storage.dir=/data/target-root
server.worker.threads=4
server.socket.timeout.seconds=30
server.transfer.buffer.kb=64
server.socket.buffer.kb=256
```

## Start

Server:

```bash
java -jar target/file-sync-agent-1.0-SNAPSHOT.jar sync-receiver.properties
```

Client:

```bash
java -jar target/file-sync-agent-1.0-SNAPSHOT.jar sync-agent.properties
```

When deploying manually, keep the main jar and the `lib/` directory together.

Or start from the packaged app directory:

```bash
cd target/app
chmod +x bin/*.sh
bin/start-server.sh
bin/start-client.sh
bin/stop.sh server
bin/stop.sh client
```

Or distribute the zip package:

```bash
unzip target/file-sync-agent-1.0-SNAPSHOT.zip
cd file-sync-agent
bin/start-server.sh
```

Default script config paths:

- client: `conf/sync-agent.properties`
- server: `conf/sync-receiver.properties`

You can also pass a custom config file path as the first argument to the startup scripts.

If you need extra JVM parameters, use `JAVA_TOOL_OPTIONS`, for example:

```bash
JAVA_TOOL_OPTIONS="-Xms256m -Xmx512m" bin/start-client.sh
```

## Path Mapping

If the client sends:

```properties
target.node1.remote.dir=/data/target
```

And the server stores under:

```properties
server.storage.dir=/srv/file-sync
```

Then `daily/a.txt` is stored as:

```text
/srv/file-sync/data/target/daily/a.txt
```

## Logs

Default file:

```text
logs/file-sync-agent.log
```

You can change the log directory with:

```bash
LOG_DIR=/opt/file-sync-agent/logs
```

When a receiver becomes unavailable, the client logs failure counts and marks the target offline only after the configured threshold. A later successful heartbeat or file transfer logs a recovery message and returns the target to online status.

## Protocol Responses

Current error codes include:

- `INVALID_HEADER`
- `INVALID_TOKEN`
- `INVALID_REQUEST_TYPE`
- `INVALID_PATH`
- `UNEXPECTED_EOF`
- `CHECKSUM_MISMATCH`
- `IO_ERROR`

## Limitations

- No delete sync
- No resume support
- Token auth is basic; use a trusted network or add TLS/tunneling outside this app
