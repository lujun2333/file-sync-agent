package org.example;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class TcpFileReceiverServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(TcpFileReceiverServer.class);

    private final TcpReceiverConfig config;
    private final ExecutorService workers;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private ServerSocket serverSocket;

    public TcpFileReceiverServer(TcpReceiverConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        this.workers = Executors.newFixedThreadPool(config.workerThreads(), namedFactory("tcp-receiver"));
    }

    public void start() throws IOException {
        Files.createDirectories(config.storageDir());
        serverSocket = new ServerSocket(config.port(), 50, InetAddress.getByName(config.bindHost()));
        LOGGER.info("tcp receiver started at {}:{}, storageDir={}",
                config.bindHost(), config.port(), config.storageDir());

        while (running.get()) {
            try {
                final Socket socket = serverSocket.accept();
                socket.setSoTimeout(config.socketTimeoutSeconds() * 1000);
                socket.setReceiveBufferSize(config.socketBufferBytes());
                socket.setSendBufferSize(config.socketBufferBytes());
                workers.submit(new Runnable() {
                    @Override
                    public void run() {
                        handle(socket);
                    }
                });
            } catch (SocketException e) {
                if (running.get()) {
                    throw e;
                }
            } catch (RejectedExecutionException e) {
                LOGGER.error("receiver worker pool rejected task", e);
            }
        }
    }

    private void handle(Socket socket) {
        DataOutputStream output = null;
        String requestId = "unknown";
        String relativePath = "unknown";
        String requestType = "unknown";
        try {
            String remote = String.valueOf(socket.getRemoteSocketAddress());
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream(),
                    config.transferBufferBytes()));
            output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(),
                    config.transferBufferBytes()));

            int magic = input.readInt();
            int version = input.readInt();
            if (magic != TcpProtocol.MAGIC || version != TcpProtocol.VERSION) {
                writeResponse(output, TcpProtocol.Status.ERR, "INVALID_HEADER", "invalid protocol header");
                return;
            }

            requestId = input.readUTF();
            requestType = input.readUTF();
            String token = input.readUTF();
            if (!config.token().equals(token)) {
                writeResponse(output, TcpProtocol.Status.ERR, "INVALID_TOKEN", "invalid token");
                LOGGER.warn("tcp receive rejected requestId={} remote={} code=INVALID_TOKEN", requestId, remote);
                return;
            }

            if (TcpProtocol.RequestType.HEARTBEAT.name().equals(requestType)) {
                writeResponse(output, TcpProtocol.Status.OK, "HEARTBEAT_ACK", "heartbeat acknowledged");
                LOGGER.debug("heartbeat ack requestId={} remote={}", requestId, remote);
                return;
            }
            if (!TcpProtocol.RequestType.FILE.name().equals(requestType)) {
                writeResponse(output, TcpProtocol.Status.ERR, "INVALID_REQUEST_TYPE", "invalid request type");
                return;
            }

            relativePath = input.readUTF();
            long fileSize = input.readLong();
            long lastModified = input.readLong();
            int digestLength = input.readInt();
            byte[] expectedDigest = new byte[digestLength];
            input.readFully(expectedDigest);

            Path destination = resolveDestination(relativePath);
            if (isDuplicate(destination, fileSize, lastModified, expectedDigest)) {
                writeResponse(output, TcpProtocol.Status.OK, "SKIP", "already exists");
                LOGGER.info("duplicate file skipped requestId={} from {} -> {}", requestId, remote, destination);
                return;
            }

            writeResponse(output, TcpProtocol.Status.OK, "READY", "send file");
            Files.createDirectories(destination.getParent());
            Path tempFile = destination.getParent().resolve(destination.getFileName().toString()
                    + ".part-" + UUID.randomUUID().toString());

            MessageDigest digest = newDigest();
            try {
                copyToTempFile(input, tempFile, fileSize, digest, config.transferBufferBytes());
                byte[] actualDigest = digest.digest();
                if (!Arrays.equals(expectedDigest, actualDigest)) {
                    throw new ProtocolException("CHECKSUM_MISMATCH", "checksum mismatch");
                }
                moveIntoPlace(tempFile, destination);
                Files.setLastModifiedTime(destination, FileTime.fromMillis(lastModified));
            } catch (IOException e) {
                deleteQuietly(tempFile);
                throw e;
            }

            writeResponse(output, TcpProtocol.Status.OK, "STORED", "stored " + relativePath);
            LOGGER.info("received file requestId={} from {} -> {}", requestId, remote, destination);
        } catch (ProtocolException e) {
            if (output != null) {
                try {
                    writeResponse(output, TcpProtocol.Status.ERR, e.code(), e.getMessage());
                } catch (IOException ignored) {
                }
            }
            LOGGER.warn("tcp receive rejected requestId={} type={} file={} code={} message={}",
                    requestId, requestType, relativePath, e.code(), e.getMessage());
        } catch (IOException e) {
            if (output != null) {
                try {
                    writeResponse(output, TcpProtocol.Status.ERR, "IO_ERROR", e.getMessage());
                } catch (IOException ignored) {
                }
            }
            LOGGER.error("tcp receive failed requestId={} type={} file={}", requestId, requestType, relativePath, e);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private Path resolveDestination(String relativePath) throws IOException {
        Path relative = java.nio.file.Paths.get(relativePath).normalize();
        if (relative.isAbsolute() || startsWithParentTraversal(relative)) {
            throw new ProtocolException("INVALID_PATH", "invalid relative path: " + relativePath);
        }
        Path destination = config.storageDir().resolve(relative).normalize();
        if (!destination.startsWith(config.storageDir())) {
            throw new ProtocolException("INVALID_PATH", "path escapes storage dir: " + relativePath);
        }
        return destination;
    }

    private boolean isDuplicate(Path destination, long fileSize, long lastModified, byte[] expectedDigest) throws IOException {
        if (!Files.exists(destination) || Files.isDirectory(destination)) {
            return false;
        }
        if (Files.size(destination) != fileSize) {
            return false;
        }
        if (Files.getLastModifiedTime(destination).toMillis() != lastModified) {
            return false;
        }
        return Arrays.equals(expectedDigest, TcpFileTransferClient.sha256(destination));
    }

    private static boolean startsWithParentTraversal(Path relative) {
        return relative.getNameCount() > 0 && "..".equals(relative.getName(0).toString());
    }

    private static void copyToTempFile(
            InputStream input,
            Path tempFile,
            long expectedSize,
            MessageDigest digest,
            int bufferBytes)
            throws IOException {
        byte[] buffer = new byte[bufferBytes];
        long remaining = expectedSize;
        try (BufferedOutputStream output = new BufferedOutputStream(Files.newOutputStream(tempFile), bufferBytes)) {
            while (remaining > 0) {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new ProtocolException("UNEXPECTED_EOF", "unexpected end of stream");
                }
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    private static void moveIntoPlace(Path tempFile, Path destination) throws IOException {
        try {
            Files.move(tempFile, destination,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(tempFile, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static MessageDigest newDigest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 not available", e);
        }
    }

    private static void writeResponse(
            DataOutputStream output,
            TcpProtocol.Status status,
            String code,
            String message
    ) throws IOException {
        output.writeUTF(status.name());
        output.writeUTF(code);
        output.writeUTF(message);
        output.flush();
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        workers.shutdownNow();
        LOGGER.info("tcp receiver stopped");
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

    private static final class ProtocolException extends IOException {
        private final String code;

        private ProtocolException(String code, String message) {
            super(message);
            this.code = code;
        }

        String code() {
            return code;
        }
    }
}
