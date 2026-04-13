package org.example;

import java.nio.file.Path;
import java.nio.file.Paths;

public final class App {
    private App() {
    }

    public static void main(String[] args) throws Exception {
        Path configPath = args.length > 0
                ? Paths.get(args[0])
                : Paths.get("sync-agent.properties");
        SyncAgentConfig config = SyncAgentConfig.load(configPath);
        DirectorySyncAgent agent = new DirectorySyncAgent(config);
        Runtime.getRuntime().addShutdownHook(new Thread(agent::close));
        agent.start();
    }
}
