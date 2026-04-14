package org.example;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

final class TcpFileTransferClient implements FileTransferClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(TcpFileTransferClient.class);
    private static final int DEFAULT_TRANSFER_BUFFER_BYTES = 64 * 1024;
    private static final int DEFAULT_SOCKET_BUFFER_BYTES = 256 * 1024;
    private static final int DEFAULT_DIGEST_CACHE_SIZE = 1024;

    private final int transferBufferBytes;
    private final int socketBufferBytes;
    private final int digestCacheSize;
    private final Map<Path, DigestCacheEntry> digestCache;

    TcpFileTransferClient() {
        this(DEFAULT_TRANSFER_BUFFER_BYTES, DEFAULT_SOCKET_BUFFER_BYTES, DEFAULT_DIGEST_CACHE_SIZE);
    }

    TcpFileTransferClient(int transferBufferBytes, int socketBufferBytes, int digestCacheSize) {
        this.transferBufferBytes = transferBufferBytes;
        this.socketBufferBytes = socketBufferBytes;
        this.digestCacheSize = digestCacheSize;
        this.digestCache = new LinkedHashMap<Path, DigestCacheEntry>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Path, DigestCacheEntry> eldest) {
                return size() > TcpFileTransferClient.this.digestCacheSize;
            }
        };
    }

    @Override
    public void syncFile(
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

        long fileSize = Files.size(sourceFile);
        long lastModified = Files.getLastModifiedTime(sourceFile).toMillis();
        byte[] digest = cachedSha256(sourceFile, latestSnapshot);
        String relative = joinRemotePath(target.remoteDir(), relativePath);
        String requestId = UUID.randomUUID().toString();

        IOException lastError = null;
        int maxAttempts = target.maxRetries() + 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                transferOnce(sourceFile, target, relative, fileSize, lastModified, digest, requestId, attempt, maxAttempts);
                return;
            } catch (IOException e) {
                lastError = e;
                if (attempt == maxAttempts) {
                    break;
                }
                LOGGER.warn("tcp transfer retry requestId={} target={} file={} attempt={}/{} reason={}",
                        requestId, target, relative, attempt, maxAttempts, e.getMessage());
                Thread.sleep(target.retryBackoffMs());
            }
        }

        throw new IOException("tcp transfer failed after " + maxAttempts + " attempts, requestId=" + requestId,
                lastError);
    }

    @Override
    public void sendHeartbeat(SyncTarget target) throws IOException {
        String requestId = UUID.randomUUID().toString();
        Socket socket = connect(target);
        try {
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), transferBufferBytes));
            writeEnvelope(output, requestId, TcpProtocol.RequestType.HEARTBEAT, target.token());
            output.flush();

            Response response = readResponse(new DataInputStream(new BufferedInputStream(socket.getInputStream(), transferBufferBytes)));
            if (response.status != TcpProtocol.Status.OK) {
                throw new IOException("heartbeat failed: code=" + response.code + ", message=" + response.message);
            }
            LOGGER.debug("heartbeat success requestId={} target={} message={}", requestId, target, response.message);
        } finally {
            socket.close();
        }
    }

    private void transferOnce(
            Path sourceFile,
            SyncTarget target,
            String relative,
            long fileSize,
            long lastModified,
            byte[] digest,
            String requestId,
            int attempt,
            int maxAttempts
    ) throws IOException {
        Socket socket = connect(target);

        try {
            LOGGER.debug("tcp transfer start requestId={} target={} file={} attempt={}/{} size={}",
                    requestId, target, relative, attempt, maxAttempts, fileSize);

            DataOutputStream outputStream = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), transferBufferBytes));
            writeEnvelope(outputStream, requestId, TcpProtocol.RequestType.FILE, target.token());
            outputStream.writeUTF(relative);
            outputStream.writeLong(fileSize);
            outputStream.writeLong(lastModified);
            outputStream.writeInt(digest.length);
            outputStream.write(digest);
            outputStream.flush();

            DataInputStream inputStream = new DataInputStream(new BufferedInputStream(socket.getInputStream(), transferBufferBytes));
            Response preflight = readResponse(inputStream);
            if (preflight.status != TcpProtocol.Status.OK) {
                throw new IOException("serverStatus=" + preflight.status + ", code=" + preflight.code + ", message=" + preflight.message);
            }
            if ("SKIP".equals(preflight.code)) {
                LOGGER.info("tcp transfer skipped requestId={} target={} file={} message={}",
                        requestId, target, relative, preflight.message);
                return;
            }
            if (!"READY".equals(preflight.code)) {
                throw new IOException("unexpected preflight code=" + preflight.code + ", message=" + preflight.message);
            }

            byte[] buffer = new byte[transferBufferBytes];
            try (InputStream inputStreamFile = new BufferedInputStream(Files.newInputStream(sourceFile), transferBufferBytes)) {
                int read;
                while ((read = inputStreamFile.read(buffer)) >= 0) {
                    outputStream.write(buffer, 0, read);
                }
            }
            outputStream.flush();

            Response finalResponse = readResponse(inputStream);
            if (finalResponse.status != TcpProtocol.Status.OK) {
                throw new IOException("serverStatus=" + finalResponse.status + ", code=" + finalResponse.code + ", message=" + finalResponse.message);
            }

            LOGGER.info("tcp transfer success requestId={} target={} file={} message={}",
                    requestId, target, relative, finalResponse.message);
        } finally {
            socket.close();
        }
    }

    private Socket connect(SyncTarget target) throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(socketBufferBytes);
        socket.setSendBufferSize(socketBufferBytes);
        socket.connect(
                new InetSocketAddress(target.host(), target.port()),
                target.connectTimeoutSeconds() * 1000);
        socket.setSoTimeout(target.connectTimeoutSeconds() * 1000);
        return socket;
    }

    private static void writeEnvelope(
            DataOutputStream output,
            String requestId,
            TcpProtocol.RequestType requestType,
            String token
    ) throws IOException {
        output.writeInt(TcpProtocol.MAGIC);
        output.writeInt(TcpProtocol.VERSION);
        output.writeUTF(requestId);
        output.writeUTF(requestType.name());
        output.writeUTF(token);
    }

    private static Response readResponse(DataInputStream input) throws IOException {
        return new Response(
                TcpProtocol.Status.valueOf(input.readUTF()),
                input.readUTF(),
                input.readUTF()
        );
    }

    byte[] cachedSha256(Path path, DirectorySyncAgent.FileSnapshot snapshot) throws IOException {
        if (digestCacheSize == 0) {
            return sha256(path, transferBufferBytes);
        }

        Path normalizedPath = path.toAbsolutePath().normalize();
        synchronized (digestCache) {
            DigestCacheEntry cached = digestCache.get(normalizedPath);
            if (cached != null && cached.snapshot.equals(snapshot)) {
                return cached.digest;
            }
        }

        byte[] digest = sha256(path, transferBufferBytes);
        synchronized (digestCache) {
            digestCache.put(normalizedPath, new DigestCacheEntry(snapshot, digest));
        }
        return digest;
    }

    static byte[] sha256(Path path) throws IOException {
        return sha256(path, DEFAULT_TRANSFER_BUFFER_BYTES);
    }

    static byte[] sha256(Path path, int bufferBytes) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[bufferBytes];
        try (InputStream inputStream = new DigestInputStream(
                new BufferedInputStream(Files.newInputStream(path), bufferBytes), digest)) {
            while (inputStream.read(buffer) >= 0) {
                // consume stream to update digest
            }
        }
        return digest.digest();
    }

    private static MessageDigest newDigest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 not available", e);
        }
    }

    private static String joinRemotePath(String baseDir, Path relativePath) {
        String normalizedBase = trimLeadingSlashes(baseDir.replace('\\', '/'));
        String normalizedRelative = relativePath.toString().replace('\\', '/');
        if (normalizedBase.isEmpty()) {
            return normalizedRelative;
        }
        if (normalizedBase.endsWith("/")) {
            return normalizedBase + normalizedRelative;
        }
        return normalizedBase + "/" + normalizedRelative;
    }

    private static String trimLeadingSlashes(String value) {
        int index = 0;
        while (index < value.length() && value.charAt(index) == '/') {
            index++;
        }
        return value.substring(index);
    }

    private static final class Response {
        private final TcpProtocol.Status status;
        private final String code;
        private final String message;

        private Response(TcpProtocol.Status status, String code, String message) {
            this.status = status;
            this.code = code;
            this.message = message;
        }
    }

    private static final class DigestCacheEntry {
        private final DirectorySyncAgent.FileSnapshot snapshot;
        private final byte[] digest;

        private DigestCacheEntry(DirectorySyncAgent.FileSnapshot snapshot, byte[] digest) {
            this.snapshot = snapshot;
            this.digest = digest;
        }
    }
}
