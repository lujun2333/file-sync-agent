package org.example;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TcpFileTransferClientTest {
    @TempDir
    Path tempDir;

    @Test
    void transfersFileToTcpReceiver() throws Exception {
        Path receiverDir = Files.createDirectory(tempDir.resolve("receiver"));
        int port = freePort();
        StartedServer startedServer = startServer(receiverDir, port);

        try {
            Path sourceFile = tempDir.resolve("source.txt");
            Files.write(sourceFile, "payload".getBytes(StandardCharsets.UTF_8));

            SyncTarget target = target(port, "secret-token");
            DirectorySyncAgent.FileSnapshot snapshot = DirectorySyncAgent.FileSnapshot.capture(sourceFile);

            new TcpFileTransferClient().syncFile(sourceFile, Paths.get("daily/file.txt"), snapshot, target);

            Path targetFile = receiverDir.resolve(Paths.get("incoming/daily/file.txt"));
            assertTrue(waitForFile(targetFile), "target file should exist");
            assertEquals("payload", new String(Files.readAllBytes(targetFile), StandardCharsets.UTF_8));
        } finally {
            startedServer.close();
        }
    }

    @Test
    void skipsDuplicateFileWithoutRewriting() throws Exception {
        Path receiverDir = Files.createDirectory(tempDir.resolve("receiver-dup"));
        int port = freePort();
        StartedServer startedServer = startServer(receiverDir, port);

        try {
            Path sourceFile = tempDir.resolve("dup.txt");
            Files.write(sourceFile, "payload".getBytes(StandardCharsets.UTF_8));
            SyncTarget target = target(port, "secret-token");
            DirectorySyncAgent.FileSnapshot snapshot = DirectorySyncAgent.FileSnapshot.capture(sourceFile);
            TcpFileTransferClient client = new TcpFileTransferClient();

            client.syncFile(sourceFile, Paths.get("daily/file.txt"), snapshot, target);
            Path targetFile = receiverDir.resolve(Paths.get("incoming/daily/file.txt"));
            assertTrue(waitForFile(targetFile), "target file should exist");
            FileTime firstModified = Files.getLastModifiedTime(targetFile);

            Thread.sleep(50L);
            client.syncFile(sourceFile, Paths.get("daily/file.txt"), snapshot, target);
            FileTime secondModified = Files.getLastModifiedTime(targetFile);

            assertEquals(firstModified, secondModified);
        } finally {
            startedServer.close();
        }
    }

    @Test
    void heartbeatSucceeds() throws Exception {
        Path receiverDir = Files.createDirectory(tempDir.resolve("receiver-heartbeat"));
        int port = freePort();
        StartedServer startedServer = startServer(receiverDir, port);

        try {
            new TcpFileTransferClient().sendHeartbeat(target(port, "secret-token"));
        } finally {
            startedServer.close();
        }
    }

    @Test
    void returnsServerErrorForInvalidToken() throws Exception {
        Path receiverDir = Files.createDirectory(tempDir.resolve("receiver-invalid"));
        int port = freePort();
        StartedServer startedServer = startServer(receiverDir, port);

        try {
            Path sourceFile = tempDir.resolve("bad-token.txt");
            Files.write(sourceFile, "payload".getBytes(StandardCharsets.UTF_8));

            SyncTarget target = target(port, "wrong-token");
            DirectorySyncAgent.FileSnapshot snapshot = DirectorySyncAgent.FileSnapshot.capture(sourceFile);

            IOException exception = assertThrows(IOException.class,
                    () -> new TcpFileTransferClient().syncFile(sourceFile, Paths.get("daily/file.txt"), snapshot, target));
            assertTrue(exception.getMessage().contains("requestId="));
            assertTrue(exception.getCause().getMessage().contains("INVALID_TOKEN"));
        } finally {
            startedServer.close();
        }
    }

    private StartedServer startServer(Path receiverDir, int port) throws Exception {
        TcpReceiverConfig receiverConfig = new TcpReceiverConfig(
                "127.0.0.1",
                port,
                "secret-token",
                receiverDir,
                2,
                10,
                64 * 1024,
                256 * 1024);
        final TcpFileReceiverServer server = new TcpFileReceiverServer(receiverConfig);
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final Future<?> future = executor.submit(new Callable<Object>() {
            @Override
            public Object call() throws Exception {
                server.start();
                return null;
            }
        });
        Thread.sleep(300L);
        return new StartedServer(server, executor, future);
    }

    private static SyncTarget target(int port, String token) {
        return new SyncTarget(
                "node1",
                "127.0.0.1",
                port,
                token,
                "/incoming",
                10,
                1,
                50L);
    }

    private static int freePort() throws IOException {
        ServerSocket serverSocket = new ServerSocket(0);
        try {
            return serverSocket.getLocalPort();
        } finally {
            serverSocket.close();
        }
    }

    private static boolean waitForFile(Path path) throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            if (Files.exists(path)) {
                return true;
            }
            Thread.sleep(100L);
        }
        return false;
    }

    private static final class StartedServer implements AutoCloseable {
        private final TcpFileReceiverServer server;
        private final ExecutorService executor;
        private final Future<?> future;

        private StartedServer(TcpFileReceiverServer server, ExecutorService executor, Future<?> future) {
            this.server = server;
            this.executor = executor;
            this.future = future;
        }

        @Override
        public void close() {
            server.close();
            future.cancel(true);
            executor.shutdownNow();
        }
    }
}
