package org.example;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

final class RetryQueueStore {
    private final Path queueDir;

    RetryQueueStore(Path queueDir) {
        this.queueDir = queueDir;
    }

    void ensureInitialized() throws IOException {
        Files.createDirectories(queueDir);
    }

    void enqueue(String targetName, Path relativePath, String lastError) throws IOException {
        ensureInitialized();

        Properties properties = new Properties();
        Path file = queueFile(targetName, relativePath);
        if (Files.exists(file)) {
            try (InputStream inputStream = Files.newInputStream(file)) {
                properties.load(inputStream);
            }
        } else {
            properties.setProperty("target.name", targetName);
            properties.setProperty("relative.path", normalizeRelativePath(relativePath));
            properties.setProperty("created.at", Long.toString(System.currentTimeMillis()));
        }

        int attempts = Integer.parseInt(properties.getProperty("attempt.count", "0")) + 1;
        properties.setProperty("attempt.count", Integer.toString(attempts));
        properties.setProperty("updated.at", Long.toString(System.currentTimeMillis()));
        properties.setProperty("last.error", trimError(lastError));

        try (OutputStream outputStream = Files.newOutputStream(file)) {
            properties.store(outputStream, "file-sync-agent retry queue");
        }
    }

    List<RetryEntry> listEntries() throws IOException {
        ensureInitialized();
        List<RetryEntry> result = new ArrayList<RetryEntry>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(queueDir, "*.properties")) {
            for (Path file : stream) {
                Properties properties = new Properties();
                try (InputStream inputStream = Files.newInputStream(file)) {
                    properties.load(inputStream);
                }
                result.add(new RetryEntry(
                        file,
                        properties.getProperty("target.name"),
                        java.nio.file.Paths.get(properties.getProperty("relative.path")),
                        Integer.parseInt(properties.getProperty("attempt.count", "0")),
                        properties.getProperty("last.error", "")
                ));
            }
        }
        return result;
    }

    void remove(RetryEntry entry) throws IOException {
        Files.deleteIfExists(entry.file());
    }

    void remove(String targetName, Path relativePath) throws IOException {
        Files.deleteIfExists(queueFile(targetName, relativePath));
    }

    private Path queueFile(String targetName, Path relativePath) {
        String key = targetName + "|" + normalizeRelativePath(relativePath);
        return queueDir.resolve(sha1(key) + ".properties");
    }

    private static String normalizeRelativePath(Path relativePath) {
        return relativePath.toString().replace('\\', '/');
    }

    private static String trimError(String value) {
        if (value == null) {
            return "";
        }
        if (value.length() <= 1000) {
            return value;
        }
        return value.substring(0, 1000);
    }

    private static String sha1(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte item : bytes) {
                builder.append(String.format("%02x", item));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 not available", e);
        }
    }

    static final class RetryEntry {
        private final Path file;
        private final String targetName;
        private final Path relativePath;
        private final int attemptCount;
        private final String lastError;

        RetryEntry(Path file, String targetName, Path relativePath, int attemptCount, String lastError) {
            this.file = file;
            this.targetName = targetName;
            this.relativePath = relativePath;
            this.attemptCount = attemptCount;
            this.lastError = lastError;
        }

        Path file() {
            return file;
        }

        String targetName() {
            return targetName;
        }

        Path relativePath() {
            return relativePath;
        }

        int attemptCount() {
            return attemptCount;
        }

        String lastError() {
            return lastError;
        }
    }
}
