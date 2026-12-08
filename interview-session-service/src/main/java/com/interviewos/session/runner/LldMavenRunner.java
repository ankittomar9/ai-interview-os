package com.interviewos.session.runner;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient;
import com.interviewos.session.sandbox.document.ProblemDocument;
import com.interviewos.session.sandbox.dto.ExecutionResultResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Component
public class LldMavenRunner implements TrackRunner {

    private static final Pattern MVN_EXIT_PATTERN = Pattern.compile("MVN_EXIT:(\\d+)");
    private static final Pattern SUREFIRE_BLOCK_PATTERN = Pattern.compile("===SUREFIRE_START([\\s\\S]*?)===SUREFIRE_END");
    private static final Pattern XML_FILE_PATTERN = Pattern.compile("===FILE:.*?\\n([\\s\\S]*?)(?====FILE:|$)");

    @Value("${runner.maven.image:ai-interview-os/lld-runner:latest}")
    private String runnerImage;

    @Value("${runner.maven.timeout-seconds:240}")
    private int timeoutSeconds;

    private DockerClient dockerClient;
    private boolean isDockerAvailable = false;
    private boolean isInitialized = false;

    // Constructor for testing / injection
    public LldMavenRunner(DockerClient dockerClient) {
        this.dockerClient = dockerClient;
        this.isDockerAvailable = dockerClient != null;
        this.isInitialized = true;
    }

    public LldMavenRunner() {}

    public synchronized boolean isDockerReady() {
        ensureDockerInitialized();
        if (!isDockerAvailable || dockerClient == null) {
            return false;
        }
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private synchronized void ensureDockerInitialized() {
        if (isInitialized) return;
        try {
            URI dockerHostUri;
            String dockerHostEnv = System.getenv("DOCKER_HOST");
            if (dockerHostEnv != null && !dockerHostEnv.isBlank()) {
                dockerHostUri = URI.create(dockerHostEnv);
            } else if (new File("/var/run/docker.sock").exists()) {
                dockerHostUri = URI.create("unix:///var/run/docker.sock");
            } else if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                dockerHostUri = URI.create("npipe:////./pipe/docker_engine");
            } else {
                dockerHostUri = URI.create("unix:///var/run/docker.sock");
            }

            DefaultDockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
                    .withDockerHost(dockerHostUri.toString())
                    .build();

            ZerodepDockerHttpClient httpClient = new ZerodepDockerHttpClient.Builder()
                    .dockerHost(dockerHostUri)
                    .sslConfig(config.getSSLConfig())
                    .maxConnections(50)
                    .build();

            this.dockerClient = DockerClientImpl.getInstance(config, httpClient);
            this.dockerClient.pingCmd().exec();
            this.isDockerAvailable = true;
            log.info("🐳 Docker Java client initialized lazily for LLD Maven Sandbox. Image: {}, Host: {}", runnerImage, dockerHostUri);
        } catch (Throwable t) {
            this.isDockerAvailable = false;
            log.warn("⚠️ Docker daemon unavailable for LLD Maven Runner: {}. Sandbox will return ENGINE_UNAVAILABLE.", t.getMessage());
        } finally {
            this.isInitialized = true;
        }
    }

    @Override
    public boolean supports(ProblemDocument problem) {
        if (problem == null) return false;
        String profile = problem.getBuildProfile();
        return "maven-spring".equalsIgnoreCase(profile) || "maven-workspace".equalsIgnoreCase(profile);
    }

    @Override
    public ExecutionResultResponse run(Long sessionId, ProblemDocument problem, Map<String, String> candidateFiles, String language) {
        log.info("🚀 Initiating LLD Spring Boot Maven execution for session {} [problem: {}]", sessionId, problem.getProblemSlug());

        Path tempWorkspace = null;
        try {
            // 1. Create temporary isolated workspace directory
            tempWorkspace = Files.createTempDirectory("lld-ws-" + sessionId + "-" + System.currentTimeMillis());

            // 2. Stage skeleton + whitelisted candidate files + server-only hidden tests.
            //    V8-01 (SPEC V-2.0.8): whitelist rejections are collected and reported, never silent.
            List<String> droppedPaths = stageWorkspaceFiles(tempWorkspace, problem, candidateFiles, sessionId);

            // 3. Ensure lazy Docker client is initialized
            ensureDockerInitialized();

            // 4. Execute via Docker container
            ExecutionResultResponse resp;
            if (isDockerAvailable && dockerClient != null) {
                resp = executeInDocker(tempWorkspace.toFile());
            } else {
                resp = executeFallbackSimulation(problem, candidateFiles);
            }
            if (resp != null) {
                resp = resp.toBuilder().droppedFilesCount(droppedPaths.size()).build();
            }
            return resp;

        } catch (Exception e) {
            log.error("Failed executing LLD Maven project: {}", e.getMessage(), e);
            return ExecutionResultResponse.builder()
                    .status("ENGINE_UNAVAILABLE")
                    .totalTests(0)
                    .passedTests(0)
                    .executionTimeMs(0.0)
                    .memoryUsedMb(0.0)
                    .stdout("")
                    .stderr("Execution engine error: " + e.getMessage())
                    .compilerOutput("")
                    .testResults(List.of())
                    .build();
        } finally {
            cleanupDirectory(tempWorkspace);
        }
    }

    @Override
    public ExecutionResultResponse runWithVolume(Long sessionId, ProblemDocument problem, String volumeName) {
        log.info("🚀 Initiating LLD Spring Boot Maven execution directly from Docker volume '{}' for session {} [problem: {}]",
                volumeName, sessionId, problem.getProblemSlug());
        ensureDockerInitialized();

        if (isDockerAvailable && dockerClient != null) {
            return executeInDockerVolume(volumeName, problem);
        } else {
            return executeFallbackSimulation(problem, Map.of());
        }
    }

    private ExecutionResultResponse executeInDockerVolume(String volumeName, ProblemDocument problem) {
        String containerId = null;
        Path tempHiddenTestsDir = null;
        try {
            HostConfig hostConfig = HostConfig.newHostConfig()
                    .withNetworkMode("none")
                    .withMemory(768L * 1024 * 1024) // 768MB RAM
                    .withNanoCPUs(2_000_000_000L)   // 2 CPU cores
                    .withAutoRemove(false)
                    .withBinds(new Bind(volumeName, new Volume("/workspace")));

            String cmdScript = "cd /workspace && rm -rf target/surefire-reports && mvn -o -B test; echo MVN_EXIT:$?; " +
                    "echo ===SUREFIRE_START; for f in target/surefire-reports/TEST-*.xml; do [ -f \"$f\" ] && echo ===FILE:$f && cat \"$f\"; done; echo ===SUREFIRE_END";

            CreateContainerResponse container = executeWithNoHttpRetry(() ->
                    dockerClient.createContainerCmd(runnerImage)
                            .withHostConfig(hostConfig)
                            .withCmd("sh", "-c", cmdScript)
                            .exec(),
                    "createContainer(volume)");

            containerId = container.getId();

            // 1. Prepare canonical overlay directory: non-editable starter files (pom.xml, models, configs) + hidden tests
            tempHiddenTestsDir = Files.createTempDirectory("lld-canonical-overlay-");

            Set<String> editablePaths = new HashSet<>(problem.getEditablePaths() != null ? problem.getEditablePaths() : List.of());
            if (problem.getStarterFiles() != null) {
                for (Map.Entry<String, String> entry : problem.getStarterFiles().entrySet()) {
                    String relativePath = normalizeRelativePath(entry.getKey());
                    if (!isEditablePath(relativePath, editablePaths)) {
                        writeFile(tempHiddenTestsDir, relativePath, entry.getValue());
                    }
                }
            }

            // 2. Inject hidden tests
            if (problem.getHiddenTestFiles() != null && !problem.getHiddenTestFiles().isEmpty()) {
                for (Map.Entry<String, String> entry : problem.getHiddenTestFiles().entrySet()) {
                    writeFile(tempHiddenTestsDir, entry.getKey(), entry.getValue());
                }
            }

            // 3. Copy canonical overlay directly over /workspace in the container
            final String cidForCopy = containerId;
            final String overlayPath = tempHiddenTestsDir.toAbsolutePath().toString();
            executeWithNoHttpRetry(() -> {
                dockerClient.copyArchiveToContainerCmd(cidForCopy)
                        .withHostResource(overlayPath)
                        .withRemotePath("/workspace")
                        .withDirChildrenOnly(true)
                        .exec();
                return null;
            }, "copyArchiveToContainer(volume)");

            final String cidForStart = containerId;
            executeWithNoHttpRetry(() -> {
                dockerClient.startContainerCmd(cidForStart).exec();
                return null;
            }, "startContainer(volume)");

            // Collect logs
            StringBuilder logOutput = new StringBuilder();
            ResultCallback.Adapter<Frame> logCallback = new ResultCallback.Adapter<>() {
                @Override
                public void onNext(Frame frame) {
                    if (frame != null && frame.getPayload() != null) {
                        logOutput.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }
            };

            dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withFollowStream(true)
                    .exec(logCallback);

            WaitContainerResultCallback waitCallback = new WaitContainerResultCallback();
            dockerClient.waitContainerCmd(containerId).exec(waitCallback);

            boolean completed = waitCallback.awaitCompletion(timeoutSeconds, TimeUnit.SECONDS);

            if (!completed) {
                log.warn("⏱️ Maven test execution timed out after {} seconds. Killing container {}.", timeoutSeconds, containerId);
                try {
                    dockerClient.killContainerCmd(containerId).exec();
                } catch (Exception ignored) {}

                try {
                    logCallback.close();
                } catch (Exception ignored) {}

                return ExecutionResultResponse.builder()
                        .status("TIMEOUT")
                        .totalTests(0)
                        .passedTests(0)
                        .executionTimeMs(timeoutSeconds * 1000.0)
                        .memoryUsedMb(512.0)
                        .stdout("")
                        .stderr("Execution timed out after " + timeoutSeconds + " seconds.")
                        .compilerOutput("")
                        .testResults(List.of())
                        .build();
            }

            try {
                logCallback.awaitCompletion(5, TimeUnit.SECONDS);
                logCallback.close();
            } catch (Exception ignored) {}

            return parseExecutionOutput(logOutput.toString());

        } catch (Exception e) {
            log.error("Docker container volume execution failed: {}", e.getMessage(), e);
            return ExecutionResultResponse.builder()
                    .status("ENGINE_UNAVAILABLE")
                    .totalTests(0)
                    .passedTests(0)
                    .executionTimeMs(0.0)
                    .memoryUsedMb(0.0)
                    .stdout("")
                    .stderr("Execution engine error: " + e.getMessage())
                    .compilerOutput("")
                    .testResults(List.of())
                    .build();
        } finally {
            if (containerId != null) {
                try {
                    dockerClient.removeContainerCmd(containerId).withForce(true).exec();
                } catch (Exception ignored) {}
            }
            if (tempHiddenTestsDir != null) {
                cleanupDirectory(tempHiddenTestsDir);
            }
        }
    }

    private ExecutionResultResponse executeInDocker(File workspaceDir) {
        String containerId = null;
        try {
            HostConfig hostConfig = HostConfig.newHostConfig()
                    .withNetworkMode("none")
                    .withMemory(768L * 1024 * 1024) // 768MB RAM
                    .withNanoCPUs(2_000_000_000L)   // 2 CPU cores
                    .withAutoRemove(false);

            String cmdScript = "cd /workspace && rm -rf target/surefire-reports && mvn -o -B test; echo MVN_EXIT:$?; " +
                    "echo ===SUREFIRE_START; for f in target/surefire-reports/TEST-*.xml; do [ -f \"$f\" ] && echo ===FILE:$f && cat \"$f\"; done; echo ===SUREFIRE_END";

            CreateContainerResponse container = executeWithNoHttpRetry(() ->
                    dockerClient.createContainerCmd(runnerImage)
                            .withHostConfig(hostConfig)
                            .withCmd("sh", "-c", cmdScript)
                            .exec(),
                    "createContainer");

            containerId = container.getId();

            // Stream candidate workspace files directly into container /workspace
            final String cidForCopy = containerId;
            executeWithNoHttpRetry(() -> {
                dockerClient.copyArchiveToContainerCmd(cidForCopy)
                        .withHostResource(workspaceDir.getAbsolutePath())
                        .withRemotePath("/workspace")
                        .withDirChildrenOnly(true)
                        .exec();
                return null;
            }, "copyArchiveToContainer");

            final String cidForStart = containerId;
            executeWithNoHttpRetry(() -> {
                dockerClient.startContainerCmd(cidForStart).exec();
                return null;
            }, "startContainer");

            // Collect logs
            StringBuilder logOutput = new StringBuilder();
            ResultCallback.Adapter<Frame> logCallback = new ResultCallback.Adapter<>() {
                @Override
                public void onNext(Frame frame) {
                    if (frame != null && frame.getPayload() != null) {
                        logOutput.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }
            };

            dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withFollowStream(true)
                    .exec(logCallback);

            // Await completion with timeout
            WaitContainerResultCallback waitCallback = new WaitContainerResultCallback();
            dockerClient.waitContainerCmd(containerId).exec(waitCallback);

            boolean completed = waitCallback.awaitCompletion(timeoutSeconds, TimeUnit.SECONDS);

            if (!completed) {
                log.warn("⏱️ Maven test execution timed out after {} seconds. Killing container {}.", timeoutSeconds, containerId);
                try {
                    dockerClient.killContainerCmd(containerId).exec();
                } catch (Exception ignored) {}

                try {
                    logCallback.close();
                } catch (Exception ignored) {}

                return ExecutionResultResponse.builder()
                        .status("TIMEOUT")
                        .totalTests(0)
                        .passedTests(0)
                        .executionTimeMs(timeoutSeconds * 1000.0)
                        .memoryUsedMb(512.0)
                        .stdout("")
                        .stderr("Execution timed out after " + timeoutSeconds + " seconds.")
                        .compilerOutput("")
                        .testResults(List.of())
                        .build();
            }

            // Ensure log stream has completed flushing before parsing
            try {
                logCallback.awaitCompletion(5, TimeUnit.SECONDS);
                logCallback.close();
            } catch (Exception ignored) {}

            return parseExecutionOutput(logOutput.toString());

        } catch (Exception e) {
            log.error("Docker container execution failed: {}", e.getMessage(), e);
            return ExecutionResultResponse.builder()
                    .status("ENGINE_UNAVAILABLE")
                    .totalTests(0)
                    .passedTests(0)
                    .executionTimeMs(0.0)
                    .memoryUsedMb(0.0)
                    .stdout("")
                    .stderr("Docker execution failed: " + e.getMessage())
                    .compilerOutput("")
                    .testResults(List.of())
                    .build();
        } finally {
            if (containerId != null) {
                try {
                    dockerClient.removeContainerCmd(containerId).withForce(true).exec();
                } catch (Exception ignored) {}
            }
        }
    }

    public ExecutionResultResponse parseExecutionOutput(String rawOutput) {
        int exitCode = 0;
        Matcher exitMatcher = MVN_EXIT_PATTERN.matcher(rawOutput);
        if (exitMatcher.find()) {
            try {
                exitCode = Integer.parseInt(exitMatcher.group(1));
            } catch (NumberFormatException ignored) {}
        }

        List<ExecutionResultResponse.TestCaseResult> allResults = new ArrayList<>();
        Matcher surefireMatcher = SUREFIRE_BLOCK_PATTERN.matcher(rawOutput);
        if (surefireMatcher.find()) {
            String surefireBlock = surefireMatcher.group(1);
            Matcher fileMatcher = XML_FILE_PATTERN.matcher(surefireBlock);
            while (fileMatcher.find()) {
                String xmlContent = fileMatcher.group(1).trim();
                allResults.addAll(SurefireParser.parseSurefireXml(xmlContent));
            }
        }

        int totalTests = allResults.size();
        int passedTests = (int) allResults.stream().filter(r -> "PASS".equalsIgnoreCase(r.status())).count();

        // Compile failure check: Maven exited with non-zero and produced NO valid failing surefire testcase reports
        if (exitCode != 0) {
            if (totalTests == 0 || (passedTests == totalTests && totalTests > 0)) {
                return ExecutionResultResponse.builder()
                        .status("COMPILE_ERROR")
                        .totalTests(0)
                        .passedTests(0)
                        .executionTimeMs(0.0)
                        .memoryUsedMb(0.0)
                        .stdout(rawOutput)
                        .stderr("Maven compilation failed.")
                        .compilerOutput(extractCompilerOutput(rawOutput))
                        .testResults(List.of())
                        .build();
            }
        }

        String overallStatus = (totalTests > 0 && passedTests == totalTests) ? "PASSED"
                : (passedTests > 0 ? "PARTIAL" : "FAILED");

        double totalDurationMs = allResults.stream().mapToDouble(ExecutionResultResponse.TestCaseResult::durationMs).sum();

        return ExecutionResultResponse.builder()
                .status(overallStatus)
                .totalTests(totalTests)
                .passedTests(passedTests)
                .executionTimeMs(totalDurationMs > 0 ? totalDurationMs : 1250.0)
                .memoryUsedMb(384.0)
                .stdout(rawOutput)
                .stderr("")
                .compilerOutput("")
                .testResults(allResults)
                .build();
    }

    private String extractCompilerOutput(String fullLog) {
        StringBuilder sb = new StringBuilder();
        String[] lines = fullLog.split("\\r?\\n");
        boolean capturing = false;
        for (String line : lines) {
            if (line.contains("[ERROR]") || line.contains("COMPILATION ERROR")) {
                capturing = true;
            }
            if (capturing) {
                sb.append(line).append("\n");
            }
        }
        return sb.length() > 0 ? sb.toString() : fullLog;
    }

    private ExecutionResultResponse executeFallbackSimulation(ProblemDocument problem, Map<String, String> candidateFiles) {
        log.warn("⚠️ Docker daemon unavailable for LLD Maven Runner. Sandbox cannot execute containerized Maven test suite.");
        return ExecutionResultResponse.builder()
                .status("ENGINE_UNAVAILABLE")
                .totalTests(problem.getSampleTests() != null ? problem.getSampleTests().size() : 0)
                .passedTests(0)
                .executionTimeMs(0.0)
                .memoryUsedMb(0.0)
                .stdout("")
                .stderr("Docker daemon unavailable — LLD sandbox requires Docker socket access to execute Maven test runner.")
                .compilerOutput("")
                .testResults(List.of())
                .build();
    }

    private void writeFile(Path baseDir, String relativePath, String content) throws IOException {
        Path target = baseDir.resolve(relativePath).normalize();
        if (!target.startsWith(baseDir)) {
            throw new SecurityException("Path traversal attempt detected: " + relativePath);
        }
        Files.createDirectories(target.getParent());
        Files.writeString(target, content != null ? content : "", StandardCharsets.UTF_8);
    }

    /**
     * V8-01 (SPEC V-2.0.8): assembles the ephemeral run workspace (starter skeleton, whitelisted
     * candidate writes, server-only hidden JUnit tests) and returns every candidate path rejected
     * by the editablePaths whitelist so the caller can surface the count in the run result.
     */
    List<String> stageWorkspaceFiles(Path tempWorkspace, ProblemDocument problem, Map<String, String> candidateFiles, Long sessionId) throws IOException {
        List<String> droppedPaths = new ArrayList<>();

        // 1. Starter skeleton (pom.xml, domain skeletons, configs)
        if (problem.getStarterFiles() != null) {
            for (Map.Entry<String, String> entry : problem.getStarterFiles().entrySet()) {
                writeFile(tempWorkspace, entry.getKey(), entry.getValue());
            }
        }

        // 2. Candidate writes, STRICTLY constrained to the editablePaths whitelist
        Set<String> allowedPaths = new HashSet<>(problem.getEditablePaths() != null ? problem.getEditablePaths() : List.of());
        if (candidateFiles != null) {
            for (Map.Entry<String, String> entry : candidateFiles.entrySet()) {
                String relativePath = normalizeRelativePath(entry.getKey());
                if (isEditablePath(relativePath, allowedPaths)) {
                    writeFile(tempWorkspace, relativePath, entry.getValue());
                } else {
                    droppedPaths.add(relativePath);
                }
            }
        }

        if (!droppedPaths.isEmpty()) {
            log.warn("🔒 Dropped {} candidate write(s) outside the editablePaths whitelist for session {} [problem: {}]: {}",
                    droppedPaths.size(), sessionId, problem.getProblemSlug(), summarizePaths(droppedPaths));
        }

        // 3. Server-only hidden JUnit test files (never present in the editor volume)
        if (problem.getHiddenTestFiles() != null) {
            for (Map.Entry<String, String> entry : problem.getHiddenTestFiles().entrySet()) {
                writeFile(tempWorkspace, entry.getKey(), entry.getValue());
            }
        }

        return droppedPaths;
    }

    static String normalizeRelativePath(String rawPath) {
        if (rawPath == null) return "";
        String normalized = rawPath.replace('\\', '/').trim();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    /**
     * editablePaths syntax (SPEC V-2.0.8 V8-02): an entry is either an explicit file path
     * (overwrite of an existing starter file) or a non-empty directory prefix ending in '/**'
     * (create-new candidate files under that directory tree). Matching is fail-closed.
     */
    static boolean isEditablePath(String relativePath, Set<String> editablePaths) {
        if (relativePath == null || relativePath.isBlank() || editablePaths == null || editablePaths.isEmpty()) {
            return false;
        }
        String candidate = normalizeRelativePath(relativePath);
        if (editablePaths.contains(candidate)) {
            return true;
        }
        for (String allowed : editablePaths) {
            if (allowed == null) {
                continue;
            }
            String prefix = normalizeRelativePath(allowed);
            if (prefix.endsWith("/**")) {
                String dir = prefix.substring(0, prefix.length() - 3);
                if (!dir.isEmpty() && candidate.startsWith(dir) && candidate.length() > dir.length() && candidate.charAt(dir.length()) == '/') {
                    return true;
                }
            }
        }
        return false;
    }

    private static String summarizePaths(List<String> paths) {
        int shown = Math.min(paths.size(), 10);
        String joined = String.join(", ", paths.subList(0, shown));
        return paths.size() > shown ? joined + ", ...(" + (paths.size() - shown) + " more)" : joined;
    }

    // QB-59: single retry on transient stale keep-alive NoHttpResponseException from docker-socket-proxy
    static <T> T executeWithNoHttpRetry(java.util.function.Supplier<T> action, String operation) {
        try {
            return action.get();
        } catch (RuntimeException ex) {
            if (isNoHttpResponseException(ex)) {
                log.warn("QB-59: Transient NoHttpResponseException on {}; retrying once...", operation);
                return action.get();
            }
            throw ex;
        }
    }

    static boolean isNoHttpResponseException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 16) {
            String name = cur.getClass().getName();
            String msg = cur.getMessage();
            if (name.contains("NoHttpResponse") || (msg != null && msg.contains("NoHttpResponse"))) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private void cleanupDirectory(Path dir) {
        if (dir != null && Files.exists(dir)) {
            try {
                Files.walk(dir)
                        .sorted(Comparator.reverseOrder())
                        .map(Path::toFile)
                        .forEach(File::delete);
            } catch (Exception e) {
                log.warn("Failed to delete temp workspace directory: {}", e.getMessage());
            }
        }
    }
}
