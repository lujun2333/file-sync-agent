package org.example;

import java.util.Objects;

public final class SyncTarget {
    private final String name;
    private final String host;
    private final int port;
    private final String token;
    private final String remoteDir;
    private final int connectTimeoutSeconds;
    private final int maxRetries;
    private final long retryBackoffMs;

    public SyncTarget(
            String name,
            String host,
            int port,
            String token,
            String remoteDir,
            int connectTimeoutSeconds,
            int maxRetries,
            long retryBackoffMs
    ) {
        this.name = Objects.requireNonNull(name, "name");
        this.host = Objects.requireNonNull(host, "host");
        this.port = port;
        this.token = Objects.requireNonNull(token, "token");
        this.remoteDir = Objects.requireNonNull(remoteDir, "remoteDir");
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        this.maxRetries = maxRetries;
        this.retryBackoffMs = retryBackoffMs;

        if (port < 1) {
            throw new IllegalArgumentException("port must be > 0");
        }
        if (connectTimeoutSeconds < 1) {
            throw new IllegalArgumentException("connectTimeoutSeconds must be > 0");
        }
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0");
        }
        if (retryBackoffMs < 0L) {
            throw new IllegalArgumentException("retryBackoffMs must be >= 0");
        }
    }

    public String name() {
        return name;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String token() {
        return token;
    }

    public String remoteDir() {
        return remoteDir;
    }

    public int connectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public long retryBackoffMs() {
        return retryBackoffMs;
    }

    @Override
    public String toString() {
        return name + "(tcp:" + host + ":" + port + ")";
    }
}
