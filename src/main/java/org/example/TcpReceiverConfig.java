package org.example;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import java.util.Properties;

public final class TcpReceiverConfig {
    private final String bindHost;
    private final int port;
    private final String token;
    private final Path storageDir;
    private final int workerThreads;
    private final int socketTimeoutSeconds;
    private final int transferBufferBytes;
    private final int socketBufferBytes;

    public TcpReceiverConfig(
            String bindHost,
            int port,
            String token,
            Path storageDir,
            int workerThreads,
            int socketTimeoutSeconds,
            int transferBufferBytes,
            int socketBufferBytes
    ) {
        this.bindHost = Objects.requireNonNull(bindHost, "bindHost");
        this.port = port;
        this.token = Objects.requireNonNull(token, "token");
        this.storageDir = Objects.requireNonNull(storageDir, "storageDir");
        this.workerThreads = workerThreads;
        this.socketTimeoutSeconds = socketTimeoutSeconds;
        this.transferBufferBytes = transferBufferBytes;
        this.socketBufferBytes = socketBufferBytes;
    }

    static TcpReceiverConfig load(Path configPath, Properties properties) {
        Path baseDir = configPath.toAbsolutePath().normalize().getParent();
        String bindHost = defaultIfBlank(properties.getProperty("server.bind.host"), "0.0.0.0");
        int port = intProperty(properties, "server.port", 9000);
        String token = requiredString(properties, "server.token");
        Path storageDir = resolvePath(baseDir, Paths.get(requiredString(properties, "server.storage.dir")));
        int workerThreads = intProperty(properties, "server.worker.threads", 4);
        int socketTimeoutSeconds = intProperty(properties, "server.socket.timeout.seconds", 30);
        int transferBufferBytes = intProperty(properties, "server.transfer.buffer.kb", 64) * 1024;
        int socketBufferBytes = intProperty(properties, "server.socket.buffer.kb", 256) * 1024;
        return new TcpReceiverConfig(bindHost, port, token, storageDir, workerThreads, socketTimeoutSeconds,
                transferBufferBytes, socketBufferBytes);
    }

    public String bindHost() {
        return bindHost;
    }

    public int port() {
        return port;
    }

    public String token() {
        return token;
    }

    public Path storageDir() {
        return storageDir;
    }

    public int workerThreads() {
        return workerThreads;
    }

    public int socketTimeoutSeconds() {
        return socketTimeoutSeconds;
    }

    public int transferBufferBytes() {
        return transferBufferBytes;
    }

    public int socketBufferBytes() {
        return socketBufferBytes;
    }

    private static String requiredString(Properties properties, String key) {
        String value = trimToNull(properties.getProperty(key));
        if (value == null) {
            throw new IllegalArgumentException("missing config: " + key);
        }
        return value;
    }

    private static int intProperty(Properties properties, String key, int defaultValue) {
        String value = trimToNull(properties.getProperty(key));
        return value == null ? defaultValue : Integer.parseInt(value);
    }

    private static Path resolvePath(Path baseDir, Path path) {
        if (path.isAbsolute()) {
            return path.normalize();
        }
        if (baseDir == null) {
            return path.toAbsolutePath().normalize();
        }
        return baseDir.resolve(path).normalize();
    }

    private static String defaultIfBlank(String value, String defaultValue) {
        String trimmed = trimToNull(value);
        return trimmed == null ? defaultValue : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
