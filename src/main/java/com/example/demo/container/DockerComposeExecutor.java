package com.example.demo.container;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.ComposeContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;


import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

public class DockerComposeExecutor {

    private static final Logger log = LoggerFactory.getLogger(DockerComposeExecutor.class);

    private final Path workDir;
    private final int exposedPort;
    private final String serviceName;
    private final String healthCheckPath;
    private ComposeContainer environment;

    public DockerComposeExecutor(Path workDir, int exposedPort,
                                 String serviceName, String healthCheckPath) {
        this.workDir = workDir;
        this.exposedPort = exposedPort;
        this.serviceName = serviceName;
        this.healthCheckPath = healthCheckPath;
    }

    /**
     * Build and start services from the student's docker-compose.yml via Testcontainers.
     * The student's file does NOT need ports defined — Testcontainers proxies via ambassador.
     */
    public void start() throws Exception {
        // Ensure docker-java uses an API version compatible with Docker 29+
//        System.setProperty("com.github.dockerjava.client.apiVersion", "1.40");
        log.info("Starting Docker Compose in {}", workDir);

        Path composeFile = workDir.resolve("docker-compose.yml");
        if (!Files.exists(composeFile)) {
            composeFile = workDir.resolve("docker-compose.yaml");
        }
        if (!Files.exists(composeFile)) {
            throw new RuntimeException("docker-compose.yml not found in " + workDir);
        }

        environment = new ComposeContainer(
                new File(composeFile.toString()))
                .withExposedService(serviceName, exposedPort)
                .withLogConsumer(serviceName, new Slf4jLogConsumer(log));

        environment.start();

        int port = environment.getServicePort(serviceName, exposedPort);
        log.info("Service '{}' started on mapped port {}", serviceName, port);
    }

    /**
     * Get the random host port mapped to the service's exposed port.
     */
    public int getMappedPort() {
        return environment.getServicePort(serviceName, exposedPort);
    }

    /**
     * Stop and remove all containers, networks, volumes.
     */
    public void stop() {
        if (environment != null) {
            environment.stop();
            log.info("Compose environment stopped");
        }
    }
}
