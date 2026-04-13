package org.example;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

public final class SyncAgentConfig {
    private final Path sourceDir;
    private final List<SyncTarget> targets;
    private final long stabilityWindowMs;
    private final int copyThreads;
    private final boolean initialSync;
    private final String rsyncBinary;
    private final String sshpassBinary;

    public SyncAgentConfig(
            Path sourceDir,
            List<SyncTarget> targets,
            long stabilityWindowMs,
            int copyThreads,
            boolean initialSync,
            String rsyncBinary,
            String sshpassBinary
    ) {
        this.sourceDir = Objects.requireNonNull(sourceDir, "sourceDir");
        this.targets = Collections.unmodifiableList(new ArrayList<SyncTarget>(Objects.requireNonNull(targets, "targets")));
        this.stabilityWindowMs = stabilityWindowMs;
        this.copyThreads = copyThreads;
        this.initialSync = initialSync;
        this.rsyncBinary = defaultIfBlank(rsyncBinary, "rsync");
        this.sshpassBinary = defaultIfBlank(sshpassBinary, "sshpass");

        if (this.targets.isEmpty()) {
            throw new IllegalArgumentException("targets must contain at least one target");
        }
        if (stabilityWindowMs < 500L) {
            throw new IllegalArgumentException("stability.window.ms must be >= 500");
        }
        if (copyThreads < 1) {
            throw new IllegalArgumentException("copy.threads must be > 0");
        }
    }

    public static SyncAgentConfig load(Path configPath) throws IOException {
        Properties properties = new Properties();
        try (InputStream inputStream = Files.newInputStream(configPath)) {
            properties.load(inputStream);
        }

        Path baseDir = configPath.toAbsolutePath().normalize().getParent();
        Path sourceDir = resolvePath(baseDir, requiredPath(properties, "source.dir"));
        List<SyncTarget> targets = parseTargets(properties, baseDir);
        long stabilityWindowMs = longProperty(properties, "stability.window.ms", 5000L);
        int copyThreads = intProperty(properties, "copy.threads", Math.max(2, Math.min(targets.size() * 2, 8)));
        boolean initialSync = Boolean.parseBoolean(properties.getProperty("initial.sync", "true"));
        String rsyncBinary = properties.getProperty("rsync.bin", "rsync");
        String sshpassBinary = properties.getProperty("sshpass.bin", "sshpass");

        return new SyncAgentConfig(
                sourceDir,
                targets,
                stabilityWindowMs,
                copyThreads,
                initialSync,
                rsyncBinary,
                sshpassBinary
        );
    }

    public Path sourceDir() {
        return sourceDir;
    }

    public List<SyncTarget> targets() {
        return targets;
    }

    public long stabilityWindowMs() {
        return stabilityWindowMs;
    }

    public int copyThreads() {
        return copyThreads;
    }

    public boolean initialSync() {
        return initialSync;
    }

    public String rsyncBinary() {
        return rsyncBinary;
    }

    public String sshpassBinary() {
        return sshpassBinary;
    }

    private static List<SyncTarget> parseTargets(Properties properties, Path baseDir) {
        String rawTargets = trimToNull(properties.getProperty("targets"));
        if (rawTargets == null) {
            throw new IllegalArgumentException("missing config: targets");
        }

        List<SyncTarget> result = new ArrayList<SyncTarget>();
        for (String item : rawTargets.split(",")) {
            String name = item.trim();
            if (!name.isEmpty()) {
                result.add(parseTarget(properties, baseDir, name));
            }
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("targets must contain at least one target");
        }
        return result;
    }

    private static SyncTarget parseTarget(Properties properties, Path baseDir, String name) {
        String prefix = "target." + name + ".";
        String host = requiredString(properties, prefix + "host");
        int port = intProperty(properties, prefix + "port", 22);
        String user = requiredString(properties, prefix + "user");
        SyncTarget.AuthType authType = SyncTarget.AuthType.parse(requiredString(properties, prefix + "auth.type"));
        String password = trimToNull(properties.getProperty(prefix + "password"));
        Path keyPath = optionalPath(baseDir, properties.getProperty(prefix + "key.path"));
        String remoteDir = requiredString(properties, prefix + "remote.dir");
        String remoteRsyncPath = defaultIfBlank(properties.getProperty(prefix + "remote.rsync.path"), "rsync");
        boolean strictHostKeyChecking = Boolean.parseBoolean(
                properties.getProperty(prefix + "strict.host.key.checking", "false"));
        int connectTimeoutSeconds = intProperty(properties, prefix + "connect.timeout.seconds", 10);

        if (authType == SyncTarget.AuthType.KEY && keyPath == null) {
            throw new IllegalArgumentException("missing config: " + prefix + "key.path");
        }
        if (authType == SyncTarget.AuthType.PASSWORD && password == null) {
            throw new IllegalArgumentException("missing config: " + prefix + "password");
        }

        return new SyncTarget(
                name,
                host,
                port,
                user,
                authType,
                password,
                keyPath,
                remoteDir,
                remoteRsyncPath,
                strictHostKeyChecking,
                connectTimeoutSeconds
        );
    }

    private static String requiredString(Properties properties, String key) {
        String value = trimToNull(properties.getProperty(key));
        if (value == null) {
            throw new IllegalArgumentException("missing config: " + key);
        }
        return value;
    }

    private static Path requiredPath(Properties properties, String key) {
        return Paths.get(requiredString(properties, key));
    }

    private static Path optionalPath(Path baseDir, String rawPath) {
        String value = trimToNull(rawPath);
        if (value == null) {
            return null;
        }
        return resolvePath(baseDir, Paths.get(value));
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

    private static long longProperty(Properties properties, String key, long defaultValue) {
        String value = trimToNull(properties.getProperty(key));
        return value == null ? defaultValue : Long.parseLong(value);
    }

    private static int intProperty(Properties properties, String key, int defaultValue) {
        String value = trimToNull(properties.getProperty(key));
        return value == null ? defaultValue : Integer.parseInt(value);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String defaultIfBlank(String value, String defaultValue) {
        String trimmed = trimToNull(value);
        return trimmed == null ? defaultValue : trimmed;
    }
}
