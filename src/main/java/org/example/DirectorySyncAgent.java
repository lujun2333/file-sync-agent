package org.example;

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
    private final SyncAgentConfig config;
    private final WatchService watchService;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService copyWorkers;
    private final Map<WatchKey, Path> watchKeys = new ConcurrentHashMap<WatchKey, Path>();
    private final Map<Path, PendingCopy> pendingCopies = new ConcurrentHashMap<Path, PendingCopy>();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final RsyncClient rsyncClient;

    public DirectorySyncAgent(SyncAgentConfig config) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.watchService = config.sourceDir().getFileSystem().newWatchService();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(namedFactory("sync-scheduler"));
        this.copyWorkers = Executors.newFixedThreadPool(config.copyThreads(), namedFactory("sync-copy"));
        this.rsyncClient = new RsyncClient(config);
    }

    public void start() throws IOException, InterruptedException {
        prepareDirectories();
        registerAll(config.sourceDir());
        if (config.initialSync()) {
            initialSync();
        }

        System.out.printf(
                "file-sync-agent started at %s%nsource=%s%ntargets=%s%nstabilityWindowMs=%d%n",
                Instant.now(), config.sourceDir(), config.targets(), config.stabilityWindowMs());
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
                System.err.printf("skip unreadable file %s: %s%n", file, exc.getMessage());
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
                        System.err.printf("rescan failed: %s%n", e.getMessage());
                    }
                }
            }
        } catch (ClosedWatchServiceException ignored) {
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
                scheduleCopy(path);
            }
        } catch (IOException e) {
            System.err.printf("failed to handle event for %s: %s%n", path, e.getMessage());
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

        FileSnapshot snapshot;
        try {
            snapshot = FileSnapshot.capture(file);
        } catch (IOException e) {
            System.err.printf("failed to capture %s: %s%n", file, e.getMessage());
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
            System.err.printf("stability check failed for %s: %s%n", file, e.getMessage());
        } catch (RejectedExecutionException ignored) {
        }
    }

    void syncToTargets(Path sourceFile, FileSnapshot snapshot) {
        Path relative = config.sourceDir().relativize(sourceFile);
        for (SyncTarget target : config.targets()) {
            try {
                rsyncClient.syncFile(sourceFile, relative, snapshot, target);
            } catch (IOException e) {
                System.err.printf("sync failed %s -> %s: %s%n", sourceFile, target, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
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

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        for (PendingCopy pendingCopy : pendingCopies.values()) {
            pendingCopy.future.cancel(false);
        }
        pendingCopies.clear();

        try {
            watchService.close();
        } catch (IOException ignored) {
        }

        scheduler.shutdownNow();
        copyWorkers.shutdownNow();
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
}
