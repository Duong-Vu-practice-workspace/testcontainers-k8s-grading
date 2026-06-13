package com.example.demo.container;

import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class K8sGradingService {

    private static final Logger log = LoggerFactory.getLogger(K8sGradingService.class);
    private static final String NAMESPACE = "default";
    private static final String BASE_IMAGE = "eclipse-temurin:21-jdk-alpine";

    /**
     * Deploy student's code as a Pod + NodePort Service on K3s.
     * Mounts the student's submission folder via hostPath, builds and runs inside the Pod.
     */
    public GradingEnvironment deploy(String workDir, int containerPort) {
        String appId = "grading-" + UUID.randomUUID().toString().substring(0, 8);
        String podName = appId;
        String serviceName = appId + "-svc";

        try (KubernetesClient client = new KubernetesClientBuilder().build()) {
            ResourceRequirements resources = new ResourceRequirementsBuilder()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("256Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .build();

            Pod pod = new PodBuilder()
                    .withNewMetadata()
                        .withName(podName)
                        .withNamespace(NAMESPACE)
                        .withLabels(Map.of("app", appId, "managed-by", "grading-service"))
                    .endMetadata()
                    .withNewSpec()
                        .addNewContainer()
                            .withName("student-app")
                            .withImage(BASE_IMAGE)
                            .withResources(resources)
                            .addNewPort()
                                .withContainerPort(containerPort)
                            .endPort()
                            .withCommand("sh", "-c",
                                    "cd /app && chmod +x mvnw && ./mvnw clean package -DskipTests -q "
                                    + "&& java -jar target/*.jar")
                            .addNewVolumeMount()
                                .withName("student-code")
                                .withMountPath("/app")
                            .endVolumeMount()
                        .endContainer()
                        .addNewVolume()
                            .withName("student-code")
                            .withNewHostPath()
                                .withPath(workDir)
                                .withType("Directory")
                            .endHostPath()
                        .endVolume()
                        .withRestartPolicy("Never")
                    .endSpec()
                    .build();

            log.info("[K8s] Creating Pod: {} with hostPath mount: {}", podName, workDir);
            client.pods().inNamespace(NAMESPACE).resource(pod).create();

            io.fabric8.kubernetes.api.model.Service service = new ServiceBuilder()
                    .withNewMetadata()
                        .withName(serviceName)
                        .withNamespace(NAMESPACE)
                        .withLabels(Map.of("app", appId))
                    .endMetadata()
                    .withNewSpec()
                        .withSelector(Map.of("app", appId))
                        .withType("NodePort")
                        .addNewPort()
                            .withProtocol("TCP")
                            .withPort(containerPort)
                            .withTargetPort(new IntOrString(containerPort))
                        .endPort()
                    .endSpec()
                    .build();

            log.info("[K8s] Creating NodePort Service: {}", serviceName);
            client.services().inNamespace(NAMESPACE).resource(service).create();

            // Wait for Pod to be Running
            log.info("[K8s] Waiting for Pod {} to start...", podName);
            client.pods().inNamespace(NAMESPACE).withName(podName)
                    .waitUntilCondition(p -> {
                        if (p.getStatus() == null) return false;
                        String phase = p.getStatus().getPhase();
                        return "Running".equals(phase) || "Failed".equals(phase);
                    }, 2, TimeUnit.MINUTES);

            // Get NodePort
            io.fabric8.kubernetes.api.model.Service freshService = client.services()
                    .inNamespace(NAMESPACE).withName(serviceName).get();
            int nodePort = freshService.getSpec().getPorts().get(0).getNodePort();
            String url = "http://127.0.0.1:" + nodePort;

            log.info("[K8s] Student app deploying at: {}", url);

            // Poll HTTP until the app is ready (build + start inside Pod)
            waitForAppReady(url, 300);

            return new GradingEnvironment(appId, podName, serviceName, url, nodePort);

        } catch (Exception e) {
            log.error("[K8s] Deploy failed, fetching pod logs before cleanup...");
            try {
                String logs = getPodLogs(podName);
                log.error("[K8s] Pod logs:\n{}", logs);
            } catch (Exception ignored) {}
            cleanup(appId);
            throw new RuntimeException("Failed to deploy to K8s: " + e.getMessage(), e);
        }
    }

    /**
     * Poll the student app HTTP endpoint until it responds or timeout.
     */
    private void waitForAppReady(String url, int timeoutSeconds) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;

        log.info("[K8s] Waiting for app to be ready at {} (timeout {}s)...", url, timeoutSeconds);

        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(java.time.Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() > 0) {
                    log.info("[K8s] App is ready! Status: {}", response.statusCode());
                    return;
                }
            } catch (Exception ignored) {
                // App not ready yet, keep polling
            }
            Thread.sleep(2000);
        }

        throw new RuntimeException("Student app did not become ready within " + timeoutSeconds + "s");
    }

    /**
     * Clean up all K8s resources for a grading environment.
     */
    public void cleanup(String appId) {
        try (KubernetesClient client = new KubernetesClientBuilder().build()) {
            log.info("[K8s] Cleaning up resources for: {}", appId);

            try {
                client.services().inNamespace(NAMESPACE).withName(appId + "-svc").delete();
                log.info("[K8s] Deleted Service: {}", appId + "-svc");
            } catch (Exception e) {
                log.warn("[K8s] Failed to delete service: {}", e.getMessage());
            }

            try {
                client.pods().inNamespace(NAMESPACE).withName(appId)
                        .withGracePeriod(0).delete();
                log.info("[K8s] Deleted Pod: {}", appId);
            } catch (Exception e) {
                log.warn("[K8s] Failed to delete pod: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.error("[K8s] Cleanup failed: {}", e.getMessage());
        }
    }

    /**
     * Get logs from the student's pod.
     */
    public String getPodLogs(String podName) {
        try (KubernetesClient client = new KubernetesClientBuilder().build()) {
            return client.pods().inNamespace(NAMESPACE).withName(podName).getLog();
        } catch (Exception e) {
            return "Failed to get logs: " + e.getMessage();
        }
    }

    public static class GradingEnvironment {
        public final String appId;
        public final String podName;
        public final String serviceName;
        public final String url;
        public final int nodePort;

        public GradingEnvironment(String appId, String podName, String serviceName,
                                  String url, int nodePort) {
            this.appId = appId;
            this.podName = podName;
            this.serviceName = serviceName;
            this.url = url;
            this.nodePort = nodePort;
        }
    }
}
