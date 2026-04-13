package org.example;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectorySyncAgentTest {
    @TempDir
    Path tempDir;

    @Test
    void capturesFileSnapshotForStableFile() throws Exception {
        Path source = Files.createDirectory(tempDir.resolve("source"));
        Path sourceFile = source.resolve("daily/part-0001.dat");
        Files.createDirectories(sourceFile.getParent());
        Files.write(sourceFile, "payload".getBytes(StandardCharsets.UTF_8));

        DirectorySyncAgent.FileSnapshot snapshot = DirectorySyncAgent.FileSnapshot.capture(sourceFile);

        assertTrue(snapshot.sameContentAs(DirectorySyncAgent.FileSnapshot.capture(sourceFile)));
    }

    @Test
    void loadsConfigFromProperties() throws IOException {
        Path configFile = tempDir.resolve("sync-agent.properties");
        String content =
                "source.dir=./source\n" +
                "targets=node1,node2\n" +
                "stability.window.ms=6000\n" +
                "copy.threads=3\n" +
                "initial.sync=false\n" +
                "target.node1.host=10.0.0.11\n" +
                "target.node1.port=22\n" +
                "target.node1.user=bigdata\n" +
                "target.node1.auth.type=key\n" +
                "target.node1.key.path=./id_rsa\n" +
                "target.node1.remote.dir=/data/target\n" +
                "target.node2.host=10.0.0.12\n" +
                "target.node2.port=22\n" +
                "target.node2.user=bigdata\n" +
                "target.node2.auth.type=password\n" +
                "target.node2.password=secret\n" +
                "target.node2.remote.dir=/data/target\n";
        Files.write(configFile, content.getBytes(StandardCharsets.UTF_8));

        SyncAgentConfig config = SyncAgentConfig.load(configFile);

        assertEquals(configFile.getParent().resolve("source").normalize(), config.sourceDir());
        assertEquals(2, config.targets().size());
        assertEquals(6000L, config.stabilityWindowMs());
        assertEquals(3, config.copyThreads());
        assertFalse(config.initialSync());
        assertEquals(configFile.getParent().resolve("id_rsa").normalize(), config.targets().get(0).keyPath());
    }

    @Test
    void buildsRsyncCommandForKeyAndPasswordTargets() {
        SyncAgentConfig config = new SyncAgentConfig(
                tempDir.resolve("source"),
                Arrays.asList(keyTarget(), passwordTarget()),
                500,
                2,
                false,
                "rsync",
                "sshpass");

        List<String> keyCommand = RsyncCommandBuilder.build(
                config,
                tempDir.resolve("source").resolve("file.txt"),
                Paths.get("file.txt"),
                keyTarget());
        String sshCommand = keyCommand.get(6);
        assertTrue(sshCommand.contains("ssh -p 22"));
        assertTrue(sshCommand.contains("-o ConnectTimeout=10"));
        assertTrue(sshCommand.contains("-o StrictHostKeyChecking=no"));
        assertTrue(sshCommand.contains("-o UserKnownHostsFile=/dev/null"));
        assertTrue(sshCommand.contains("-i " + RsyncCommandBuilder.shellQuote(keyTarget().keyPath().toString())));
        assertTrue(sshCommand.contains("-o BatchMode=yes"));

        List<String> passwordCommand = RsyncCommandBuilder.build(
                config,
                tempDir.resolve("source").resolve("dir").resolve("file.txt"),
                Paths.get("dir/file.txt"),
                passwordTarget());
        assertEquals("sshpass", passwordCommand.get(0));
        assertTrue(passwordCommand.contains("bigdata@10.0.0.12:'/data/target/dir/file.txt'"));
    }

    private static SyncTarget keyTarget() {
        return new SyncTarget(
                "node1",
                "10.0.0.11",
                22,
                "bigdata",
                SyncTarget.AuthType.KEY,
                null,
                Paths.get("/tmp/id_rsa"),
                "/data/target",
                "rsync",
                false,
                10);
    }

    private static SyncTarget passwordTarget() {
        return new SyncTarget(
                "node2",
                "10.0.0.12",
                22,
                "bigdata",
                SyncTarget.AuthType.PASSWORD,
                "secret",
                null,
                "/data/target",
                "rsync",
                false,
                10);
    }
}
