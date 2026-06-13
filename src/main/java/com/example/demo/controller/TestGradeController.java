package com.example.demo.controller;

import com.example.demo.container.K8sGradingService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/test")
public class TestGradeController {

    private static final Logger log = LoggerFactory.getLogger(TestGradeController.class);

    private static final String SUBMISSION_PATH = "submission/demo";
    private static final int CONTAINER_PORT = 8080;

    @Autowired
    private K8sGradingService k8sGradingService;

    @PostMapping("/grade")
    public ResponseEntity<Map<String, Object>> testGrade() {
        String submissionId = UUID.randomUUID().toString();
        java.nio.file.Path workDir = java.nio.file.Paths.get(SUBMISSION_PATH).toAbsolutePath();
        K8sGradingService.GradingEnvironment env = null;

        log.info("=== Test Grading Start ===");
        log.info("Submission: {}", submissionId);
        log.info("Work dir: {}", workDir);

        try {
            // Step 1: Deploy Pod + Service on K3s
            log.info("[1/4] Deploying to K3s...");
            env = k8sGradingService.deploy(workDir.toString(), CONTAINER_PORT);
            log.info("[1/4] Student app running at: {}", env.url);

            // Step 2: Run test plan
            log.info("[2/4] Running test plan...");
            TestPlanResult testResult = runTestPlan(env.url);

            // Step 3: Get logs for debugging
            log.info("[3/4] Fetching pod logs...");
            String podLogs = k8sGradingService.getPodLogs(env.podName);

            // Step 4: Cleanup
            log.info("[4/4] Cleaning up K8s resources...");
            k8sGradingService.cleanup(env.appId);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("submissionId", submissionId);
            response.put("status", "completed");
            response.put("nodePort", env.nodePort);
            response.put("score", testResult.score);
            response.put("totalTests", testResult.total);
            response.put("passedTests", testResult.passed);
            response.put("tests", testResult.tests);
            response.put("podLogs", podLogs);

            log.info("=== Test Grading Done: {}/{} passed, score={}/10 ===",
                    testResult.passed, testResult.total, testResult.score);

            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("Test grading failed", e);
            if (env != null) {
                k8sGradingService.cleanup(env.appId);
            }

            Map<String, Object> error = new LinkedHashMap<>();
            error.put("status", "error");
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    // ======================== TEST PLAN ========================
    // Hardcoded scenarios for submission/demo
    // Demo app: GET /api/v1/test/1 -> {"id": <int>, "name": <string>}

    private TestPlanResult runTestPlan(String baseUrl) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        int passed = 0;
        int total = 0;
        java.util.List<Map<String, Object>> tests = new java.util.ArrayList<>();

        // Test 1: GET /api/v1/test/1 returns 200
        total++;
        Map<String, Object> t1 = runTest(client, baseUrl, "GET", "/api/v1/test/1", 200);
        tests.add(t1);
        if ((boolean) t1.get("passed")) passed++;

        // Test 2: Response body has correct field names and types
        // Expected: {"id": <integer>, "name": <string>}
        total++;
        Map<String, Object> t2 = runTest(client, baseUrl, "GET", "/api/v1/test/1", 200);
        String body = (String) t2.get("body");
        boolean structOk = hasFieldWithType(body, "id", "number")
                && hasFieldWithType(body, "name", "string");
        t2.put("detail", structOk
                ? "id=integer, name=string"
                : "wrong fields/types in: " + body);
        t2.put("passed", structOk);
        tests.add(t2);
        if (structOk) passed++;

        int score = (int) Math.round((double) passed / total * 10.0);

        return new TestPlanResult(passed, total, score, tests);
    }

    /**
     * Check that the JSON body contains a field with the given name and expected type.
     * type: "number" (int/long/double), "string", "boolean", "array", "object"
     */
    private boolean hasFieldWithType(String json, String fieldName, String expectedType) {
        if (json == null || json.isBlank()) return false;
        try {
            JsonObject obj = com.google.gson.JsonParser
                    .parseString(json).getAsJsonObject();
            if (!obj.has(fieldName)) return false;
            JsonElement element = obj.get(fieldName);
            return switch (expectedType) {
                case "number" -> element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber();
                case "string" -> element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
                case "boolean" -> element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean();
                case "array" -> element.isJsonArray();
                case "object" -> element.isJsonObject();
                default -> false;
            };
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, Object> runTest(HttpClient client, String baseUrl,
                                        String method, String path, int expectedStatus) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("method", method);
        result.put("path", path);
        result.put("expectedStatus", expectedStatus);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            result.put("actualStatus", response.statusCode());
            result.put("body", response.body());
            result.put("passed", response.statusCode() == expectedStatus);

        } catch (Exception e) {
            result.put("actualStatus", 0);
            result.put("body", "");
            result.put("passed", false);
            result.put("error", e.getMessage());
        }

        return result;
    }

    private static class TestPlanResult {
        final int passed;
        final int total;
        final int score;
        final java.util.List<Map<String, Object>> tests;

        TestPlanResult(int passed, int total, int score, java.util.List<Map<String, Object>> tests) {
            this.passed = passed;
            this.total = total;
            this.score = score;
            this.tests = tests;
        }
    }
}
