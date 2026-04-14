package org.example;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.file.FileVisitResult.CONTINUE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

public final class DirectorySyncAgent implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DirectorySyncAgent.class);

    private final SyncAgentConfig config;
    private final WatchService watchService;
    private final ScheduledExecutorService scheduler;
    private final ScheduledExecutorService retryScheduler;
    private final ScheduledExecutorService heartbeatScheduler;
    private final ExecutorService copyWorkers;
    private final Map<WatchKey, Path> watchKeys = new ConcurrentHashMap<WatchKey, Path>();
    private final Map<Path, PendingCopy> pendingCopies = new ConcurrentHashMap<Path, PendingCopy>();
    private final Map<String, TargetHealth> targetHealth = new ConcurrentHashMap<String, TargetHealth>();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final FileTransferClient fileTransferClient;
    private final RetryQueueStore retryQueueStore;

    public DirectorySyncAgent(SyncAgentConfig config) throws IOException {
        this(config, new DefaultFileTransferClient(config));
    }

    DirectorySyncAgent(SyncAgentConfig config, FileTransferClient fileTransferClient) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.fileTransferClient = Objects.requireNonNull(fileTransferClient, "fileTransferClient");
        this.watchService = config.sourceDir().getFileSystem().newWatchService();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(namedFactory("sync-scheduler"));
        this.retryScheduler = Executors.newSingleThreadScheduledExecutor(namedFactory("retry-scheduler"));
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(namedFactory("heartbeat-scheduler"));
        this.copyWorkers = Executors.newFixedThreadPool(config.copyThreads(), namedFactory("sync-copy"));
        this.retryQueueStore = new RetryQueueStore(config.retryQueueDir());
        this.retryQueueStore.ensureInitialized();
        for (SyncTarget target : config.targets()) {
            targetHealth.put(target.name(), new TargetHealth());
        }
    }

    public void start() throws IOException, InterruptedException {
        prepareDirectories();
        registerAll(config.sourceDir());
        processRetryQueue();
        retryScheduler.scheduleWithFixedDelay(new RetryQueueTask(),
                config.retryQueueIntervalMs(),
                config.retryQueueIntervalMs(),
                TimeUnit.MILLISECONDS);
        if (config.heartbeatIntervalMs() > 0L) {
            heartbeatScheduler.scheduleWithFixedDelay(new HeartbeatTask(),
                    config.heartbeatIntervalMs(),
                    config.heartbeatIntervalMs(),
                    TimeUnit.MILLISECONDS);
        }
        if (config.initialSync()) {
            initialSync();
        }

        LOGGER.info(
                "file-sync-agent started at {}, source={}, targets={}, stabilityWindowMs={}, copyThreads={}, retryQueueDir={}, heartbeatIntervalMs={}, heartbeatFailureThreshold={}",
                Instant.now(), config.sourceDir(), config.targets(), config.stabilityWindowMs(), config.copyThreads(),
                config.retryQueueDir(), config.heartbeatIntervalMs(), config.heartbeatFailureThreshold());
        eventLoop();
    }

    private void prepareDirectories() throws IOException {
        if (!Files.isDirectory(config.sourceDir())) {
            throw new IllegalArgumentException("source.dir does not exist or is not a directory: " + config.sourceDir());
        }
    }

    private void initialSync() throws IOException {
        Files.walkFileTree(config.sourceDir(), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                scheduleCopy(file);
                return CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                LOGGER.warn("skip unreadable file {}", file, exc);
                return CONTINUE;
            }
        });
    }

    private void eventLoop() throws InterruptedException {
        try {
            while (running.get()) {
                WatchKey key = watchService.take();
                Path watchedDir = watchKeys.get(key);
                if (watchedDir == null) {
                    key.reset();
                    continue;
                }

                boolean overflow = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    WatchEvent.Kind<?> kind = event.kind();
                    if (kind == OVERFLOW) {
                        overflow = true;
                        continue;
                    }

                    @SuppressWarnings("unchecked")
                    WatchEvent<Path> pathEvent = (WatchEvent<Path>) event;
                    Path fullPath = watchedDir.resolve(pathEvent.context());
                    handleEvent(kind, fullPath);
                }

                boolean valid = key.reset();
                if (!valid) {
                    watchKeys.remove(key);
                }

                if (overflow) {
                    try {
                        initialSync();
                    } catch (IOException e) {
                        LOGGER.error("rescan failed", e);
                    }
                }
            }
        } catch (ClosedWatchServiceException ignored) {
            LOGGER.info("watch service closed");
        }
    }

    private void handleEvent(WatchEvent.Kind<?> kind, Path path) {
        try {
            if (Files.isDirectory(path)) {
                if (kind == ENTRY_CREATE) {
                    registerAll(path);
                    initialSyncPath(path);
                }
                return;
            }

            if (kind == ENTRY_CREATE || kind == ENTRY_MODIFY) {
                LOGGER.debug("detected {} for {}", kind.name(), path);
                scheduleCopy(path);
            }
        } catch (IOException e) {
            LOGGER.error("failed to handle event for {}", path, e);
        }
    }

    private void initialSyncPath(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                scheduleCopy(file);
                return CONTINUE;
            }
        });
    }

    private void scheduleCopy(Path file) {
        if (!running.get() || !Files.exists(file) || Files.isDirectory(file)) {
            return;
        }
        if (!config.matchesFile(file)) {
            LOGGER.debug("skip file by suffix filter {}", file);
            return;
        }

        FileSnapshot snapshot;
        try {
            snapshot = FileSnapshot.capture(file);
        } catch (IOException e) {
            LOGGER.error("failed to capture {}", file, e);
            return;
        }

        try {
            PendingCopy next = new PendingCopy(
                    snapshot,
                    scheduler.schedule(new VerifyAndCopyTask(file, snapshot),
                            config.stabilityWindowMs(), TimeUnit.MILLISECONDS));
            PendingCopy previous = pendingCopies.put(file, next);
            if (previous != null) {
                previous.future.cancel(false);
            }
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void verifyAndCopy(Path file, FileSnapshot expected) {
        try {
            if (!Files.exists(file) || Files.isDirectory(file)) {
                pendingCopies.remove(file);
                return;
            }

            FileSnapshot current = FileSnapshot.capture(file);
            if (!current.equals(expected)) {
                scheduleCopy(file);
                return;
            }

            pendingCopies.remove(file);
            copyWorkers.submit(new SyncToTargetsTask(file, current));
        } catch (IOException e) {
            LOGGER.error("stability check failed for {}", file, e);
        } catch (RejectedExecutionException ignored) {
        }
    }

    void syncToTargets(Path sourceFile, FileSnapshot snapshot) {
        Path relative = config.sourceDir().relativize(sourceFile);
        for (SyncTarget target : config.targets()) {
            try {
                LOGGER.info("sync start file={} target={}", relative, target);
                fileTransferClient.syncFile(sourceFile, relative, snapshot, target);
                markTargetSuccess(target, "file transfer");
                retryQueueStore.remove(target.name(), relative);
                LOGGER.info("sync success file={} target={}", relative, target);
            } catch (IOException e) {
                markTargetFailure(target, "file transfer", e);
                LOGGER.error("sync failed file={} target={}", sourceFile, target, e);
                enqueueRetry(target, relative, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.warn("sync interrupted for {}", sourceFile, e);
                return;
            }
        }
    }

    private void enqueueRetry(SyncTarget target, Path relative, IOException e) {
        try {
            retryQueueStore.enqueue(target.name(), relative, e.getMessage());
            LOGGER.info("queued retry file={} target={} queueDir={}", relative, target, config.retryQueueDir());
        } catch (IOException queueError) {
            LOGGER.error("failed to enqueue retry file={} target={}", relative, target, queueError);
        }
    }

    private void processRetryQueue() {
        try {
            for (RetryQueueStore.RetryEntry entry : retryQueueStore.listEntries()) {
                processRetryEntry(entry);
            }
        } catch (IOException e) {
            LOGGER.error("failed to process retry queue", e);
        }
    }

    private void processRetryEntry(RetryQueueStore.RetryEntry entry) {
        SyncTarget target = config.findTargetByName(entry.targetName());
        if (target == null) {
            LOGGER.warn("remove retry entry with missing target {}", entry.targetName());
            removeRetryEntry(entry);
            return;
        }

        Path sourceFile = config.sourceDir().resolve(entry.relativePath()).normalize();
        if (!Files.exists(sourceFile) || Files.isDirectory(sourceFile)) {
            LOGGER.warn("remove stale retry entry for missing file {}", sourceFile);
            removeRetryEntry(entry);
            return;
        }
        if (!config.matchesFile(sourceFile)) {
            LOGGER.info("remove retry entry filtered by suffix {}", sourceFile);
            removeRetryEntry(entry);
            return;
        }

        try {
            FileSnapshot snapshot = FileSnapshot.capture(sourceFile);
            LOGGER.info("retry queued file={} target={} previousAttempts={}",
                    entry.relativePath(), target, entry.attemptCount());
            fileTransferClient.syncFile(sourceFile, entry.relativePath(), snapshot, target);
            markTargetSuccess(target, "retry");
            removeRetryEntry(entry);
            LOGGER.info("retry success file={} target={}", entry.relativePath(), target);
        } catch (IOException e) {
            markTargetFailure(target, "retry", e);
            LOGGER.warn("retry failed file={} target={} attemptCount={} reason={}",
                    entry.relativePath(), target, entry.attemptCount(), e.getMessage());
            enqueueRetry(target, entry.relativePath(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void removeRetryEntry(RetryQueueStore.RetryEntry entry) {
        try {
            retryQueueStore.remove(entry);
        } catch (IOException e) {
            LOGGER.error("failed to remove retry entry {}", entry.file(), e);
        }
    }

    private void registerAll(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                WatchKey key = dir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY);
                watchKeys.put(key, dir);
                return CONTINUE;
            }
        });
    }

    boolean isTargetOffline(String targetName) {
        TargetHealth health = targetHealth.get(targetName);
        return health != null && health.offline.get();
    }

    int consecutiveFailures(String targetName) {
        TargetHealth health = targetHealth.get(targetName);
        return health == null ? 0 : health.consecutiveFailures.get();
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        LOGGER.info("shutting down file-sync-agent");

        for (PendingCopy pendingCopy : pendingCopies.values()) {
            pendingCopy.future.cancel(false);
        }
        pendingCopies.clear();

        try {
            watchService.close();
        } catch (IOException ignored) {
        }

        scheduler.shutdownNow();
        retryScheduler.shutdownNow();
        heartbeatScheduler.shutdownNow();
        copyWorkers.shutdownNow();
    }

    private void sendHeartbeats() {
        for (SyncTarget target : config.targets()) {
            try {
                fileTransferClient.sendHeartbeat(target);
                markTargetSuccess(target, "heartbeat");
            } catch (IOException e) {
                markTargetFailure(target, "heartbeat", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void markTargetSuccess(SyncTarget target, String action) {
        TargetHealth health = targetHealth.get(target.name());
        if (health == null) {
            return;
        }

        int previousFailures = health.consecutiveFailures.getAndSet(0);
        boolean wasOffline = health.offline.getAndSet(false);
        health.lastSuccessEpochMs = System.currentTimeMillis();

        if (wasOffline) {
            LOGGER.info("target recovered target={} action={} previousConsecutiveFailures={}",
                    target, action, previousFailures);
        } else {
            LOGGER.debug("target healthy target={} action={}", target, action);
        }
    }

    private void markTargetFailure(SyncTarget target, String action, IOException error) {
        TargetHealth health = targetHealth.get(target.name());
        if (health == null) {
            LOGGER.warn("target failure target={} action={} reason={}", target, action, error.getMessage());
            return;
        }

        int failures = health.consecutiveFailures.incrementAndGet();
        health.lastFailureEpochMs = System.currentTimeMillis();

        if (failures >= config.heartbeatFailureThreshold()) {
            if (health.offline.compareAndSet(false, true)) {
                LOGGER.warn(
                        "target marked offline target={} action={} consecutiveFailures={} threshold={} reason={}",
                        target, action, failures, config.heartbeatFailureThreshold(), error.getMessage());
            } else {
                LOGGER.debug("target still offline target={} action={} consecutiveFailures={} reason={}",
                        target, action, failures, error.getMessage());
            }
            return;
        }

        LOGGER.warn("target failure target={} action={} consecutiveFailures={}/{} reason={}",
                target, action, failures, config.heartbeatFailureThreshold(), error.getMessage());
    }

    private static ThreadFactory namedFactory(final String prefix) {
        final AtomicInteger index = new AtomicInteger(1);
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable);
                thread.setName(prefix + "-" + index.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    static final class PendingCopy {
        private final FileSnapshot snapshot;
        private final Future<?> future;

        private PendingCopy(FileSnapshot snapshot, Future<?> future) {
            this.snapshot = snapshot;
            this.future = future;
        }
    }

    static final class TargetHealth {
        private final AtomicInteger consecutiveFailures = new AtomicInteger();
        private final AtomicBoolean offline = new AtomicBoolean(false);
        private volatile long lastSuccessEpochMs;
        private volatile long lastFailureEpochMs;
    }

    static final class FileSnapshot {
        private final long size;
        private final FileTime lastModifiedTime;

        private FileSnapshot(long size, FileTime lastModifiedTime) {
            this.size = size;
            this.lastModifiedTime = lastModifiedTime;
        }

        static FileSnapshot capture(Path path) throws IOException {
            return new FileSnapshot(Files.size(path), Files.getLastModifiedTime(path));
        }

        boolean sameContentAs(FileSnapshot other) {
            return size == other.size && lastModifiedTime.equals(other.lastModifiedTime);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof FileSnapshot)) {
                return false;
            }
            FileSnapshot other = (FileSnapshot) obj;
            return size == other.size && lastModifiedTime.equals(other.lastModifiedTime);
        }

        @Override
        public int hashCode() {
            return Objects.hash(size, lastModifiedTime);
        }
    }

    private final class VerifyAndCopyTask implements Runnable {
        private final Path file;
        private final FileSnapshot snapshot;

        private VerifyAndCopyTask(Path file, FileSnapshot snapshot) {
            this.file = file;
            this.snapshot = snapshot;
        }

        @Override
        public void run() {
            verifyAndCopy(file, snapshot);
        }
    }

    private final class SyncToTargetsTask implements Runnable {
        private final Path file;
        private final FileSnapshot snapshot;

        private SyncToTargetsTask(Path file, FileSnapshot snapshot) {
            this.file = file;
            this.snapshot = snapshot;
        }

        @Override
        public void run() {
            syncToTargets(file, snapshot);
        }
    }

    private final class RetryQueueTask implements Runnable {
        @Override
        public void run() {
            processRetryQueue();
        }
    }

    private final class HeartbeatTask implements Runnable {
        @Override
        public void run() {
            sendHeartbeats();
        }
    }
}
