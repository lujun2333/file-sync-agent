package org.example;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class RsyncClient {
    private final SyncAgentConfig config;

    RsyncClient(SyncAgentConfig config) {
        this.config = config;
    }

    void syncFile(
            Path sourceFile,
            Path relativePath,
            DirectorySyncAgent.FileSnapshot expectedSnapshot,
            SyncTarget target
    ) throws IOException, InterruptedException {
        if (!Files.exists(sourceFile) || Files.isDirectory(sourceFile)) {
            return;
        }

        DirectorySyncAgent.FileSnapshot latestSnapshot = DirectorySyncAgent.FileSnapshot.capture(sourceFile);
        if (!latestSnapshot.sameContentAs(expectedSnapshot)) {
            return;
        }

        List<String> command = RsyncCommandBuilder.build(config, sourceFile, relativePath, target);
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.redirectErrorStream(true);
        Process process = processBuilder.start();

        String output;
        try (InputStream inputStream = process.getInputStream()) {
            output = readFully(inputStream);
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IOException("rsync exit code " + exitCode + ", output: " + output);
        }
    }

    private static String readFully(InputStream inputStream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = inputStream.read(chunk)) >= 0) {
            buffer.write(chunk, 0, read);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8).trim();
    }
}
