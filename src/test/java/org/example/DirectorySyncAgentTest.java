package org.example;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectorySyncAgentTest {
    @TempDir
    Path tempDir;

    @Test
    void capturesFileSnapshotForStableFile() throws Exception {
        Path source = Files.createDirectory(tempDir.resolve("source"));
        Path sourceFile = source.resolve("daily/part-0001.dat");
        Files.createDirectories(sourceFile.getParent());
        Files.write(sourceFile, "payload".getBytes(StandardCharsets.UTF_8));

        DirectorySyncAgent.FileSnapshot snapshot = DirectorySyncAgent.FileSnapshot.capture(sourceFile);

        assertTrue(snapshot.sameContentAs(DirectorySyncAgent.FileSnapshot.capture(sourceFile)));
    }

    @Test
    void loadsConfigFromProperties() throws IOException {
        Path configFile = tempDir.resolve("sync-agent.properties");
        String content =
                "source.dir=./source\n" +
                "targets=node1,node2\n" +
                "stability.window.ms=6000\n" +
                "copy.threads=3\n" +
                "initial.sync=false\n" +
                "file.suffixes=*.txt,*.csv\n" +
                "retry.queue.dir=./queue\n" +
                "retry.queue.interval.ms=3000\n" +
                "heartbeat.interval.ms=2000\n" +
                "heartbeat.failure.threshold=5\n" +
                "transfer.buffer.kb=128\n" +
                "socket.buffer.kb=512\n" +
                "digest.cache.size=2048\n" +
                "target.node1.host=10.0.0.11\n" +
                "target.node1.port=9000\n" +
                "target.node1.token=token-1\n" +
                "target.node1.remote.dir=/data/target\n" +
                "target.node1.max.retries=4\n" +
                "target.node1.retry.backoff.ms=1500\n" +
                "target.node2.host=10.0.0.12\n" +
                "target.node2.port=9001\n" +
                "target.node2.token=secret-token\n" +
                "target.node2.remote.dir=/data/target\n";
        Files.write(configFile, content.getBytes(StandardCharsets.UTF_8));

        SyncAgentConfig config = SyncAgentConfig.load(configFile);

        assertEquals(configFile.getParent().resolve("source").normalize(), config.sourceDir());
        assertEquals(configFile.getParent().resolve("queue").normalize(), config.retryQueueDir());
        assertEquals(3000L, config.retryQueueIntervalMs());
        assertEquals(2000L, config.heartbeatIntervalMs());
        assertEquals(5, config.heartbeatFailureThreshold());
        assertEquals(128 * 1024, config.transferBufferBytes());
        assertEquals(512 * 1024, config.socketBufferBytes());
        assertEquals(2048, config.digestCacheSize());
        assertEquals(2, config.targets().size());
        assertEquals(6000L, config.stabilityWindowMs());
        assertEquals(3, config.copyThreads());
        assertFalse(config.initialSync());
        assertEquals("token-1", config.targets().get(0).token());
        assertEquals(4, config.targets().get(0).maxRetries());
        assertEquals(1500L, config.targets().get(0).retryBackoffMs());
        assertEquals(2, config.fileSuffixes().size());
        assertTrue(config.matchesFile(tempDir.resolve("a.txt")));
        assertTrue(config.matchesFile(tempDir.resolve("b.csv")));
        assertFalse(config.matchesFile(tempDir.resolve("c.parquet")));
    }

    @Test
    void retriesFailedFilesFromPersistentQueue() throws Exception {
        Path sourceDir = Files.createDirectory(tempDir.resolve("source"));
        Path queueDir = tempDir.resolve("retry-queue");
        Path sourceFile = sourceDir.resolve("daily/file.txt");
        Files.createDirectories(sourceFile.getParent());
        Files.write(sourceFile, "payload".getBytes(StandardCharsets.UTF_8));

        SyncTarget target = new SyncTarget("node1", "127.0.0.1", 9000, "token", "/remote", 1, 0, 0L);
        SyncAgentConfig config = new SyncAgentConfig(
                sourceDir,
                Collections.singletonList(target),
                500L,
                1,
                false,
                Arrays.asList(".txt"),
                queueDir,
                1000L,
                0L,
                3,
                64 * 1024,
                256 * 1024,
                128
        );

        final AtomicInteger attempts = new AtomicInteger();
        FileTransferClient client = new FileTransferClient() {
            @Override
            public void syncFile(Path file, Path relativePath, DirectorySyncAgent.FileSnapshot expectedSnapshot, SyncTarget syncTarget)
                    throws IOException {
                if (attempts.getAndIncrement() == 0) {
                    throw new IOException("boom");
                }
            }

            @Override
            public void sendHeartbeat(SyncTarget target) {
            }
        };

        DirectorySyncAgent agent = new DirectorySyncAgent(config, client);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> future = executor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    agent.start();
                } catch (Exception ignored) {
                }
            }
        });

        try {
            Thread.sleep(300L);
            agent.syncToTargets(sourceFile, DirectorySyncAgent.FileSnapshot.capture(sourceFile));
            assertTrue(waitForCondition(() -> attempts.get() >= 2, 5000L));
            assertTrue(waitForCondition(() -> queueIsEmpty(queueDir), 5000L));
        } finally {
            agent.close();
            future.cancel(true);
            executor.shutdownNow();
        }
    }

    @Test
    void marksTargetOfflineAfterConsecutiveHeartbeatFailuresAndRecovers() throws Exception {
        Path sourceDir = Files.createDirectory(tempDir.resolve("source"));
        Path queueDir = tempDir.resolve("retry-queue");

        SyncTarget target = new SyncTarget("node1", "127.0.0.1", 9000, "token", "/remote", 1, 0, 0L);
        SyncAgentConfig config = new SyncAgentConfig(
                sourceDir,
                Collections.singletonList(target),
                500L,
                1,
                false,
                Collections.<String>emptyList(),
                queueDir,
                1000L,
                200L,
                2,
                64 * 1024,
                256 * 1024,
                128
        );

        final AtomicInteger heartbeats = new AtomicInteger();
        FileTransferClient client = new FileTransferClient() {
            @Override
            public void syncFile(Path file, Path relativePath, DirectorySyncAgent.FileSnapshot expectedSnapshot, SyncTarget syncTarget) {
            }

            @Override
            public void sendHeartbeat(SyncTarget syncTarget) throws IOException {
                if (heartbeats.getAndIncrement() < 2) {
                    throw new IOException("heartbeat down");
                }
            }
        };

        DirectorySyncAgent agent = new DirectorySyncAgent(config, client);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> future = executor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    agent.start();
                } catch (Exception ignored) {
                }
            }
        });

        try {
            assertTrue(waitForCondition(() -> agent.isTargetOffline("node1"), 5000L));
            assertTrue(waitForCondition(() -> !agent.isTargetOffline("node1"), 5000L));
            assertEquals(0, agent.consecutiveFailures("node1"));
        } finally {
            agent.close();
            future.cancel(true);
            executor.shutdownNow();
        }
    }

    private static boolean waitForCondition(Condition condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.matches()) {
                return true;
            }
            Thread.sleep(100L);
        }
        return false;
    }

    private interface Condition {
        boolean matches() throws Exception;
    }

    private static boolean queueIsEmpty(Path queueDir) throws IOException {
        if (!Files.exists(queueDir)) {
            return true;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(queueDir)) {
            return !stream.iterator().hasNext();
        }
    }
}
