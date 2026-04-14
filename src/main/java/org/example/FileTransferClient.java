package org.example;

import java.io.IOException;
import java.nio.file.Path;

interface FileTransferClient {
    void syncFile(
            Path sourceFile,
            Path relativePath,
            DirectorySyncAgent.FileSnapshot expectedSnapshot,
            SyncTarget target
    ) throws IOException, InterruptedException;

    void sendHeartbeat(SyncTarget target) throws IOException, InterruptedException;
}
