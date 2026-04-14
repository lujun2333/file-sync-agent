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
    private final List<String> fileSuffixes;
    private final Path retryQueueDir;
    private final long retryQueueIntervalMs;
    private final long heartbeatIntervalMs;
    private final int heartbeatFailureThreshold;
    private final int transferBufferBytes;
    private final int socketBufferBytes;
    private final int digestCacheSize;

    public SyncAgentConfig(
            Path sourceDir,
            List<SyncTarget> targets,
            long stabilityWindowMs,
            int copyThreads,
            boolean initialSync,
            List<String> fileSuffixes,
            Path retryQueueDir,
            long retryQueueIntervalMs,
            long heartbeatIntervalMs,
            int heartbeatFailureThreshold,
            int transferBufferBytes,
            int socketBufferBytes,
            int digestCacheSize
    ) {
        this.sourceDir = Objects.requireNonNull(sourceDir, "sourceDir");
        this.targets = Collections.unmodifiableList(new ArrayList<SyncTarget>(Objects.requireNonNull(targets, "targets")));
        this.stabilityWindowMs = stabilityWindowMs;
        this.copyThreads = copyThreads;
        this.initialSync = initialSync;
        this.fileSuffixes = Collections.unmodifiableList(new ArrayList<String>(Objects.requireNonNull(fileSuffixes, "fileSuffixes")));
        this.retryQueueDir = Objects.requireNonNull(retryQueueDir, "retryQueueDir");
        this.retryQueueIntervalMs = retryQueueIntervalMs;
        this.heartbeatIntervalMs = heartbeatIntervalMs;
        this.heartbeatFailureThreshold = heartbeatFailureThreshold;
        this.transferBufferBytes = transferBufferBytes;
        this.socketBufferBytes = socketBufferBytes;
        this.digestCacheSize = digestCacheSize;

        if (this.targets.isEmpty()) {
            throw new IllegalArgumentException("targets must contain at least one target");
        }
        if (stabilityWindowMs < 500L) {
            throw new IllegalArgumentException("stability.window.ms must be >= 500");
        }
        if (copyThreads < 1) {
            throw new IllegalArgumentException("copy.threads must be > 0");
        }
        if (retryQueueIntervalMs < 1000L) {
            throw new IllegalArgumentException("retry.queue.interval.ms must be >= 1000");
        }
        if (heartbeatIntervalMs < 0L) {
            throw new IllegalArgumentException("heartbeat.interval.ms must be >= 0");
        }
        if (heartbeatFailureThreshold < 1) {
            throw new IllegalArgumentException("heartbeat.failure.threshold must be >= 1");
        }
        if (transferBufferBytes < 4096) {
            throw new IllegalArgumentException("transfer.buffer.kb must be >= 4");
        }
        if (socketBufferBytes < 4096) {
            throw new IllegalArgumentException("socket.buffer.kb must be >= 4");
        }
        if (digestCacheSize < 0) {
            throw new IllegalArgumentException("digest.cache.size must be >= 0");
        }
    }

    public static SyncAgentConfig load(Path configPath) throws IOException {
        Properties properties = new Properties();
        try (InputStream inputStream = Files.newInputStream(configPath)) {
            properties.load(inputStream);
        }

        Path baseDir = configPath.toAbsolutePath().normalize().getParent();
        Path sourceDir = resolvePath(baseDir, requiredPath(properties, "source.dir"));
        List<SyncTarget> targets = parseTargets(properties);
        long stabilityWindowMs = longProperty(properties, "stability.window.ms", 5000L);
        int copyThreads = intProperty(properties, "copy.threads", Math.max(2, Math.min(targets.size() * 2, 8)));
        boolean initialSync = Boolean.parseBoolean(properties.getProperty("initial.sync", "true"));
        List<String> fileSuffixes = parseFileSuffixes(properties.getProperty("file.suffixes"));
        Path retryQueueDir = resolvePath(baseDir, Paths.get(
                defaultIfBlank(properties.getProperty("retry.queue.dir"), ".retry-queue")));
        long retryQueueIntervalMs = longProperty(properties, "retry.queue.interval.ms", 10000L);
        long heartbeatIntervalMs = longProperty(properties, "heartbeat.interval.ms", 30000L);
        int heartbeatFailureThreshold = intProperty(properties, "heartbeat.failure.threshold", 3);
        int transferBufferBytes = intProperty(properties, "transfer.buffer.kb", 64) * 1024;
        int socketBufferBytes = intProperty(properties, "socket.buffer.kb", 256) * 1024;
        int digestCacheSize = intProperty(properties, "digest.cache.size", 1024);

        return new SyncAgentConfig(
                sourceDir,
                targets,
                stabilityWindowMs,
                copyThreads,
                initialSync,
                fileSuffixes,
                retryQueueDir,
                retryQueueIntervalMs,
                heartbeatIntervalMs,
                heartbeatFailureThreshold,
                transferBufferBytes,
                socketBufferBytes,
                digestCacheSize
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

    public List<String> fileSuffixes() {
        return fileSuffixes;
    }

    public Path retryQueueDir() {
        return retryQueueDir;
    }

    public long retryQueueIntervalMs() {
        return retryQueueIntervalMs;
    }

    public long heartbeatIntervalMs() {
        return heartbeatIntervalMs;
    }

    public int heartbeatFailureThreshold() {
        return heartbeatFailureThreshold;
    }

    public int transferBufferBytes() {
        return transferBufferBytes;
    }

    public int socketBufferBytes() {
        return socketBufferBytes;
    }

    public int digestCacheSize() {
        return digestCacheSize;
    }

    public boolean matchesFile(Path file) {
        if (fileSuffixes.isEmpty()) {
            return true;
        }
        Path fileName = file.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        for (String suffix : fileSuffixes) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    public SyncTarget findTargetByName(String name) {
        for (SyncTarget target : targets) {
            if (target.name().equals(name)) {
                return target;
            }
        }
        return null;
    }

    private static List<SyncTarget> parseTargets(Properties properties) {
        String rawTargets = trimToNull(properties.getProperty("targets"));
        if (rawTargets == null) {
            throw new IllegalArgumentException("missing config: targets");
        }

        List<SyncTarget> result = new ArrayList<SyncTarget>();
        for (String item : rawTargets.split(",")) {
            String name = item.trim();
            if (!name.isEmpty()) {
                result.add(parseTarget(properties, name));
            }
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("targets must contain at least one target");
        }
        return result;
    }

    private static SyncTarget parseTarget(Properties properties, String name) {
        String prefix = "target." + name + ".";
        String host = requiredString(properties, prefix + "host");
        int port = intProperty(properties, prefix + "port", 9000);
        String token = requiredString(properties, prefix + "token");
        String remoteDir = requiredString(properties, prefix + "remote.dir");
        int connectTimeoutSeconds = intProperty(properties, prefix + "connect.timeout.seconds", 10);
        int maxRetries = intProperty(properties, prefix + "max.retries", 3);
        long retryBackoffMs = longProperty(properties, prefix + "retry.backoff.ms", 1000L);

        return new SyncTarget(
                name,
                host,
                port,
                token,
                remoteDir,
                connectTimeoutSeconds,
                maxRetries,
                retryBackoffMs
        );
    }

    private static List<String> parseFileSuffixes(String rawValue) {
        String value = trimToNull(rawValue);
        if (value == null) {
            return Collections.emptyList();
        }

        List<String> result = new ArrayList<String>();
        for (String item : value.split(",")) {
            String normalized = normalizeSuffix(item);
            if (normalized != null) {
                result.add(normalized);
            }
        }
        return result;
    }

    private static String normalizeSuffix(String rawValue) {
        String value = trimToNull(rawValue);
        if (value == null) {
            return null;
        }
        if (value.startsWith("*.")) {
            return value.substring(1);
        }
        if (value.startsWith(".")) {
            return value;
        }
        if (value.indexOf('*') >= 0) {
            throw new IllegalArgumentException("unsupported file suffix pattern: " + value);
        }
        return "." + value;
    }

    private static String requiredString(Properties properties, String key) {
        String value = trimToNull(properties.getProperty(key));
        if (value == null) {
            throw new IllegalArgumentException("missing config: " + key);
        }
        return value;
    }

    private static String defaultIfBlank(String value, String defaultValue) {
        String trimmed = trimToNull(value);
        return trimmed == null ? defaultValue : trimmed;
    }

    private static Path requiredPath(Properties properties, String key) {
        return Paths.get(requiredString(properties, key));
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
}
