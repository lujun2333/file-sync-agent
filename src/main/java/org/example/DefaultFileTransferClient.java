package org.example;

import java.io.IOException;
import java.nio.file.Path;

final class DefaultFileTransferClient implements FileTransferClient {
    private final FileTransferClient tcpClient;

    DefaultFileTransferClient(SyncAgentConfig config) {
        this.tcpClient = new TcpFileTransferClient(config.transferBufferBytes(), config.socketBufferBytes(),
                config.digestCacheSize());
    }

    @Override
    public void syncFile(
            Path sourceFile,
            Path relativePath,
            DirectorySyncAgent.FileSnapshot expectedSnapshot,
            SyncTarget target
    ) throws IOException, InterruptedException {
        tcpClient.syncFile(sourceFile, relativePath, expectedSnapshot, target);
    }

    @Override
    public void sendHeartbeat(SyncTarget target) throws IOException, InterruptedException {
        tcpClient.sendHeartbeat(target);
    }
}
