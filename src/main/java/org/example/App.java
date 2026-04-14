package org.example;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class App {
    private static final Logger LOGGER = LoggerFactory.getLogger(App.class);

    private App() {
    }

    public static void main(String[] args) throws Exception {
        Path configPath = args.length > 0
                ? Paths.get(args[0])
                : Paths.get("sync-agent.properties");
        LOGGER.info("starting file-sync-agent with config {}", configPath.toAbsolutePath().normalize());

        try {
            Properties properties = loadProperties(configPath);
            String mode = properties.getProperty("app.mode", "client").trim();
            if ("server".equalsIgnoreCase(mode)) {
                TcpReceiverConfig config = TcpReceiverConfig.load(configPath, properties);
                TcpFileReceiverServer server = new TcpFileReceiverServer(config);
                Runtime.getRuntime().addShutdownHook(new Thread(server::close));
                server.start();
            } else {
                SyncAgentConfig config = SyncAgentConfig.load(configPath);
                DirectorySyncAgent agent = new DirectorySyncAgent(config);
                Runtime.getRuntime().addShutdownHook(new Thread(agent::close));
                agent.start();
            }
        } catch (Exception e) {
            LOGGER.error("file-sync-agent terminated with error", e);
            throw e;
        }
    }

    private static Properties loadProperties(Path configPath) throws IOException {
        Properties properties = new Properties();
        try (InputStream inputStream = java.nio.file.Files.newInputStream(configPath)) {
            properties.load(inputStream);
        }
        return properties;
    }
}
