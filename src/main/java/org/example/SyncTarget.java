package org.example;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

public final class SyncTarget {
    private final String name;
    private final String host;
    private final int port;
    private final String user;
    private final AuthType authType;
    private final String password;
    private final Path keyPath;
    private final String remoteDir;
    private final String remoteRsyncPath;
    private final boolean strictHostKeyChecking;
    private final int connectTimeoutSeconds;

    public SyncTarget(
            String name,
            String host,
            int port,
            String user,
            AuthType authType,
            String password,
            Path keyPath,
            String remoteDir,
            String remoteRsyncPath,
            boolean strictHostKeyChecking,
            int connectTimeoutSeconds
    ) {
        this.name = Objects.requireNonNull(name, "name");
        this.host = Objects.requireNonNull(host, "host");
        this.port = port;
        this.user = Objects.requireNonNull(user, "user");
        this.authType = Objects.requireNonNull(authType, "authType");
        this.password = password;
        this.keyPath = keyPath;
        this.remoteDir = Objects.requireNonNull(remoteDir, "remoteDir");
        this.remoteRsyncPath = Objects.requireNonNull(remoteRsyncPath, "remoteRsyncPath");
        this.strictHostKeyChecking = strictHostKeyChecking;
        this.connectTimeoutSeconds = connectTimeoutSeconds;

        if (port < 1) {
            throw new IllegalArgumentException("port must be > 0");
        }
        if (connectTimeoutSeconds < 1) {
            throw new IllegalArgumentException("connectTimeoutSeconds must be > 0");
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

    public String user() {
        return user;
    }

    public AuthType authType() {
        return authType;
    }

    public String password() {
        return password;
    }

    public Path keyPath() {
        return keyPath;
    }

    public String remoteDir() {
        return remoteDir;
    }

    public String remoteRsyncPath() {
        return remoteRsyncPath;
    }

    public boolean strictHostKeyChecking() {
        return strictHostKeyChecking;
    }

    public int connectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    @Override
    public String toString() {
        return name + "(" + user + "@" + host + ":" + port + ")";
    }

    public enum AuthType {
        KEY,
        PASSWORD;

        static AuthType parse(String value) {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        }
    }
}
