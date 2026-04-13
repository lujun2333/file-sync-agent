package org.example;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class RsyncCommandBuilder {
    private RsyncCommandBuilder() {
    }

    static List<String> build(SyncAgentConfig config, Path sourceFile, Path relativePath, SyncTarget target) {
        List<String> command = new ArrayList<String>();

        if (target.authType() == SyncTarget.AuthType.PASSWORD) {
            command.add(config.sshpassBinary());
            command.add("-p");
            command.add(target.password());
        }

        command.add(config.rsyncBinary());
        command.add("-az");
        command.add("--partial");
        command.add("--no-owner");
        command.add("--no-group");
        command.add("-e");
        command.add(buildSshCommand(target));
        command.add("--rsync-path");
        command.add(buildRemoteRsyncPath(target, relativePath));
        command.add(sourceFile.toAbsolutePath().normalize().toString());
        command.add(buildDestination(target, relativePath));
        return command;
    }

    static String buildSshCommand(SyncTarget target) {
        StringBuilder builder = new StringBuilder();
        builder.append("ssh");
        builder.append(" -p ").append(target.port());
        builder.append(" -o ConnectTimeout=").append(target.connectTimeoutSeconds());
        if (target.strictHostKeyChecking()) {
            builder.append(" -o StrictHostKeyChecking=yes");
        } else {
            builder.append(" -o StrictHostKeyChecking=no");
            builder.append(" -o UserKnownHostsFile=/dev/null");
        }
        if (target.authType() == SyncTarget.AuthType.KEY && target.keyPath() != null) {
            builder.append(" -i ").append(shellQuote(target.keyPath().toString()));
            builder.append(" -o BatchMode=yes");
        }
        return builder.toString();
    }

    static String buildRemoteRsyncPath(SyncTarget target, Path relativePath) {
        String remoteFile = joinRemotePath(target.remoteDir(), relativePath);
        String parent = remoteParent(remoteFile);
        return "mkdir -p " + shellQuote(parent) + " && " + target.remoteRsyncPath();
    }

    static String buildDestination(SyncTarget target, Path relativePath) {
        String remoteFile = joinRemotePath(target.remoteDir(), relativePath);
        return target.user() + "@" + target.host() + ":" + shellQuote(remoteFile);
    }

    private static String joinRemotePath(String baseDir, Path relativePath) {
        String normalizedBase = baseDir.replace('\\', '/');
        String normalizedRelative = relativePath.toString().replace('\\', '/');
        if (normalizedBase.endsWith("/")) {
            return normalizedBase + normalizedRelative;
        }
        return normalizedBase + "/" + normalizedRelative;
    }

    private static String remoteParent(String remoteFile) {
        int index = remoteFile.lastIndexOf('/');
        if (index <= 0) {
            return ".";
        }
        return remoteFile.substring(0, index);
    }

    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
