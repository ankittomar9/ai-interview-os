package com.interviewos.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.interviewos.session.document.InterviewSessionDocument;
import com.interviewos.session.entity.InterviewSession;
import com.interviewos.session.repository.InterviewSessionMongoRepository;
import com.interviewos.session.repository.InterviewSessionRepository;
import com.interviewos.session.runner.LldMavenRunner;
import com.interviewos.session.runner.SqlPostgresRunner;
import com.interviewos.session.vault.VaultArchiveService;
import com.interviewos.session.vault.VaultController;
import com.interviewos.session.vault.VaultProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * QB-59 unit tests for FIX-10 (Vault root resolution) and FIX-11 (Docker runners NoHttpResponseException single retry).
 */
class Qb59VaultAndRunnerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("FIX-10: Relative vault folderPath resolves under vault.root and absolute folderPath stays untouched")
    void testFix10_RelativeAndAbsoluteVaultManifestResolution(@TempDir Path tempDir) throws Exception {
        Path vaultRoot = tempDir.resolve("vault-root");
        Path relFolder = vaultRoot.resolve("session-101");
        Files.createDirectories(relFolder);

        VaultArchiveService.ManifestPayload payload = VaultArchiveService.ManifestPayload.builder()
                .vaultVersion(3)
                .artifacts(List.of(
                        VaultArchiveService.ArtifactEntry.builder().path("transcript.md").kind("text").bytes(10L).sha256("a1").build(),
                        VaultArchiveService.ArtifactEntry.builder().path("report.json").kind("json").bytes(20L).sha256("a2").build()
                ))
                .missing(List.of())
                .errors(List.of())
                .build();
        objectMapper.writeValue(relFolder.resolve("manifest.json").toFile(), payload);

        Path absFolder = tempDir.resolve("external-abs-folder");
        Files.createDirectories(absFolder);
        VaultArchiveService.ManifestPayload absPayload = VaultArchiveService.ManifestPayload.builder()
                .vaultVersion(4)
                .artifacts(List.of(
                        VaultArchiveService.ArtifactEntry.builder().path("code.zip").kind("zip").bytes(30L).sha256("b1").build()
                ))
                .missing(List.of())
                .errors(List.of())
                .build();
        objectMapper.writeValue(absFolder.resolve("manifest.json").toFile(), absPayload);

        VaultProperties props = VaultProperties.builder().root(vaultRoot.toString()).build();
        InterviewSessionMongoRepository mongoRepo = mock(InterviewSessionMongoRepository.class);
        InterviewSessionRepository pgRepo = mock(InterviewSessionRepository.class);
        VaultController controller = new VaultController(props, mongoRepo, pgRepo, objectMapper);

        when(pgRepo.findById(101L)).thenReturn(Optional.of(new InterviewSession()));
        when(mongoRepo.findFirstBySessionIdOrderByCreatedAtDesc(101L)).thenReturn(Optional.of(
                InterviewSessionDocument.builder()
                        .sessionId(101L)
                        .vault(InterviewSessionDocument.VaultMetadata.builder()
                                .status("VERIFIED")
                                .folderPath("session-101")
                                .attempts(1)
                                .build())
                        .build()
        ));

        ResponseEntity<VaultController.SessionVaultResponse> relResp = controller.getSessionVault(101L);
        assertThat(relResp.getBody()).isNotNull();
        assertThat(relResp.getBody().getVaultVersion()).isEqualTo(3);
        assertThat(relResp.getBody().getArtifactCount()).isEqualTo(2);

        when(pgRepo.findById(102L)).thenReturn(Optional.of(new InterviewSession()));
        when(mongoRepo.findFirstBySessionIdOrderByCreatedAtDesc(102L)).thenReturn(Optional.of(
                InterviewSessionDocument.builder()
                        .sessionId(102L)
                        .vault(InterviewSessionDocument.VaultMetadata.builder()
                                .status("VERIFIED")
                                .folderPath(absFolder.toAbsolutePath().toString())
                                .attempts(1)
                                .build())
                        .build()
        ));

        ResponseEntity<VaultController.SessionVaultResponse> absResp = controller.getSessionVault(102L);
        assertThat(absResp.getBody()).isNotNull();
        assertThat(absResp.getBody().getVaultVersion()).isEqualTo(4);
        assertThat(absResp.getBody().getArtifactCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("FIX-11: LldMavenRunner & SqlPostgresRunner retry once on NoHttpResponseException during container creation")
    void testFix11_SingleRetryOnNoHttpResponseInBothRunners() throws Exception {
        // Test through public ReflectionTestUtils or package-private runner helper equivalent on DockerClient createContainerCmd
        DockerClient lldDocker = mock(DockerClient.class);
        CreateContainerCmd lldCreateCmd = mock(CreateContainerCmd.class);
        when(lldDocker.createContainerCmd(anyString())).thenReturn(lldCreateCmd);
        when(lldCreateCmd.withHostConfig(any())).thenReturn(lldCreateCmd);
        when(lldCreateCmd.withCmd(anyString(), anyString(), anyString())).thenReturn(lldCreateCmd);
        CreateContainerResponse okResp = new CreateContainerResponse();
        okResp.setId("cid-lld-ok");

        AtomicInteger lldCalls = new AtomicInteger();
        when(lldCreateCmd.exec()).thenAnswer(inv -> {
            if (lldCalls.incrementAndGet() == 1) {
                throw new RuntimeException("stale keep-alive", new IOException("org.apache.hc.core5.http.NoHttpResponseException: failed to respond"));
            }
            return okResp;
        });

        LldMavenRunner lldRunner = new LldMavenRunner(lldDocker);
        ReflectionTestUtils.setField(lldRunner, "runnerImage", "ai-interview-os/lld-runner:latest");
        // Verify helper via ReflectionTestUtils in com.interviewos.session.runner
        @SuppressWarnings("unchecked")
        CreateContainerResponse lldResult = ReflectionTestUtils.invokeMethod(
                LldMavenRunner.class,
                "executeWithNoHttpRetry",
                (java.util.function.Supplier<CreateContainerResponse>) () -> lldDocker.createContainerCmd("img").exec(),
                "createContainer"
        );
        assertThat(lldResult.getId()).isEqualTo("cid-lld-ok");
        assertThat(lldCalls.get()).isEqualTo(2);

        // Now verify SqlPostgresRunner retries once on NoHttpResponseException and stops after max 1 retry
        DockerClient sqlDocker = mock(DockerClient.class);
        CreateContainerCmd sqlCreateCmd = mock(CreateContainerCmd.class);
        when(sqlDocker.createContainerCmd(anyString())).thenReturn(sqlCreateCmd);
        CreateContainerResponse sqlOk = new CreateContainerResponse();
        sqlOk.setId("cid-sql-ok");

        AtomicInteger sqlCalls = new AtomicInteger();
        when(sqlCreateCmd.exec()).thenAnswer(inv -> {
            if (sqlCalls.incrementAndGet() == 1) {
                throw new RuntimeException("NoHttpResponseException from docker-socket-proxy");
            }
            return sqlOk;
        });

        CreateContainerResponse sqlResult = ReflectionTestUtils.invokeMethod(
                SqlPostgresRunner.class,
                "executeWithNoHttpRetry",
                (java.util.function.Supplier<CreateContainerResponse>) () -> sqlDocker.createContainerCmd("postgres:13-alpine").exec(),
                "createContainer"
        );
        assertThat(sqlResult.getId()).isEqualTo("cid-sql-ok");
        assertThat(sqlCalls.get()).isEqualTo(2);
        verify(sqlCreateCmd, times(2)).exec();

        // Non-NoHttpResponse exception must NOT retry
        AtomicInteger nonRetryCalls = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(
                LldMavenRunner.class,
                "executeWithNoHttpRetry",
                (java.util.function.Supplier<String>) () -> {
                    nonRetryCalls.incrementAndGet();
                    throw new IllegalStateException("syntax error");
                },
                "createContainer"
        ));
        assertThat(nonRetryCalls.get()).isEqualTo(1);
    }
}
