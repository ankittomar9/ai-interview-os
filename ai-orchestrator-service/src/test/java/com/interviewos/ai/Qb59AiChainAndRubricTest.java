package com.interviewos.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.interviewos.ai.client.AiClient;
import com.interviewos.ai.client.AiClientFactory;
import com.interviewos.ai.client.GeminiClient;
import com.interviewos.ai.client.OpenAiCompatibleClient;
import com.interviewos.ai.client.ProblemCatalogClient;
import com.interviewos.ai.client.SessionTranscriptClient;
import com.interviewos.ai.config.AiProviderProperties;
import com.interviewos.ai.config.RestClientConfig;
import com.interviewos.ai.dto.AiDialogueRequest;
import com.interviewos.ai.dto.AiDialogueResponse;
import com.interviewos.ai.model.ModelProvider;
import com.interviewos.ai.rubric.dto.ExecutionDto;
import com.interviewos.ai.rubric.dto.RubricEvaluationRequest;
import com.interviewos.ai.rubric.dto.RubricResponse;
import com.interviewos.ai.rubric.dto.TurnDto;
import com.interviewos.ai.rubric.model.RubricDimension;
import com.interviewos.ai.rubric.model.RubricSchema;
import com.interviewos.ai.rubric.service.RubricService;
import com.interviewos.ai.service.AiOrchestratorService;
import com.interviewos.ai.service.EgressTracker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * QB-59 tests covering FIX-05, FIX-06, FIX-07, FIX-08, FIX-09, and FIX-13.
 */
class Qb59AiChainAndRubricTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("FIX-05: Groq rubric failure fails over to GEMINI and records GEMINI_RUBRIC_FALLBACK; blank key falls back deterministically")
    void testFix05_RubricCrossProviderGeminiFailover() {
        AiClientFactory factory = mock(AiClientFactory.class);
        ProblemCatalogClient catalogClient = mock(ProblemCatalogClient.class);
        EgressTracker egressTracker = mock(EgressTracker.class);

        RubricService service = new RubricService(factory, catalogClient, objectMapper, egressTracker);
        ReflectionTestUtils.setField(service, "configuredProvider", "groq");
        ReflectionTestUtils.setField(service, "allowCloudFallback", true);
        ReflectionTestUtils.setField(service, "geminiApiKey", "gsk-gemini-test");

        AiClient groqClient = mock(AiClient.class);
        AiClient geminiClient = mock(AiClient.class);
        when(factory.getClient(ModelProvider.GROQ)).thenReturn(groqClient);
        when(factory.getClient(ModelProvider.GEMINI)).thenReturn(geminiClient);
        when(groqClient.generateCompletion(eq(ModelProvider.GROQ), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("401 Unauthorized"));

        String geminiJson = """
                {
                  "dimensions": [
                    { "dimension": "REQUIREMENTS_CLARIFICATION", "score": 80, "rationale": "r1", "evidence": "e1" },
                    { "dimension": "ALGORITHMIC_REASONING", "score": 85, "rationale": "r2", "evidence": "e2" },
                    { "dimension": "EDGE_CASE_THOROUGHNESS", "score": 80, "rationale": "r3", "evidence": "e3" },
                    { "dimension": "COMMUNICATION_CLARITY", "score": 85, "rationale": "r4", "evidence": "e4" },
                    { "dimension": "CODE_QUALITY", "score": 80, "rationale": "r5", "evidence": "e5" }
                  ],
                  "strengths": ["Clear"],
                  "weaknesses": [],
                  "studyPlan": ["Day 1"],
                  "executiveSummary": "Recovered via Gemini."
                }
                """;
        when(geminiClient.generateCompletion(eq(ModelProvider.GEMINI), any(), any(), eq("gsk-gemini-test"), eq("eval")))
                .thenReturn(geminiJson);

        RubricEvaluationRequest req = new RubricEvaluationRequest(
                "two-sum", "Find pair", "ALGORITHMS_DATA_STRUCTURES", "MID",
                List.of(new TurnDto("CANDIDATE", "EXPLANATION", "Using hash map", null)),
                List.of(new ExecutionDto("PASSED", 4, 4, 10.0, 10.0)), "class Main {}", "java"
        );

        RubricResponse resp = service.evaluateRubric(req);
        assertThat(resp.llmGenerated()).isTrue();
        assertThat(resp.executiveSummary()).contains("Recovered via Gemini");
        verify(egressTracker, times(1)).recordCloudCall("GEMINI_RUBRIC_FALLBACK");

        // Blank key -> deterministic without calling Gemini
        reset(egressTracker, geminiClient);
        ReflectionTestUtils.setField(service, "geminiApiKey", "");
        RubricResponse detResp = service.evaluateRubric(req);
        assertThat(detResp.llmGenerated()).isFalse();
        verify(geminiClient, never()).generateCompletion(eq(ModelProvider.GEMINI), any(), any(), any(), any());
    }

    @Test
    @DisplayName("FIX-06: OpenAiCompatibleClient GROQ rejects unlisted foreign model (e.g. gemini-2.5-flash) and uses default-model")
    void testFix06_GroqAllowedModelsRejectsForeignModelName() {
        AtomicReference<String> sentModel = new AtomicReference<>();
        ClientHttpRequestInterceptor interceptor = (req, body, ex) -> {
            try {
                JsonNode tree = objectMapper.readTree(body);
                sentModel.set(tree.path("model").asText());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            ClientHttpResponse resp = mock(ClientHttpResponse.class);
            when(resp.getStatusCode()).thenReturn(HttpStatus.OK);
            when(resp.getHeaders()).thenReturn(new HttpHeaders());
            when(resp.getBody()).thenReturn(new ByteArrayInputStream(
                    "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8)
            ));
            return resp;
        };

        AiProviderProperties props = new AiProviderProperties(Map.of(
                "groq", new AiProviderProperties.ProviderConfig(
                        "https://api.groq.com/openai/v1",
                        "llama-3.3-70b-versatile",
                        "llama-3.3-70b-versatile",
                        "llama-3.1-8b-instant",
                        "llama-3.3-70b-versatile",
                        null,
                        "groq-test-key",
                        List.of(),
                        List.of("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
                )
        ));
        EgressTracker egress = mock(EgressTracker.class);
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(
                RestClient.builder().requestInterceptor(interceptor),
                props, objectMapper, egress
        );

        String out = client.generateCompletion(ModelProvider.GROQ, "sys", "usr", "groq-test-key", "gemini-2.5-flash");
        assertThat(out).isEqualTo("ok");
        assertThat(sentModel.get()).isEqualTo("llama-3.3-70b-versatile");
    }

    @Test
    @DisplayName("FIX-06: AiOrchestratorService failover sends requested model to primary and task keyword to fallback provider")
    void testFix06_FailoverPassesTaskKeywordNotPrimaryModel() {
        AiClientFactory factory = mock(AiClientFactory.class);
        AiProviderProperties props = new AiProviderProperties(Map.of(
                "gemini", new AiProviderProperties.ProviderConfig("http://gem", "gemini-3.5-flash-lite", "gemini-3.5-flash-lite", "gemini-3.5-flash-lite", "gemini-3.5-flash-lite", null, "gem-key"),
                "groq", new AiProviderProperties.ProviderConfig("http://groq", "llama-3.3-70b-versatile", "llama-3.3-70b-versatile", "llama-3.1-8b-instant", "llama-3.3-70b-versatile", null, "groq-key", List.of(), List.of("llama-3.3-70b-versatile"))
        ));
        ProblemCatalogClient catalogClient = mock(ProblemCatalogClient.class);
        SessionTranscriptClient transcriptClient = mock(SessionTranscriptClient.class);
        AiOrchestratorService orchestrator = new AiOrchestratorService(factory, props, catalogClient, transcriptClient, objectMapper);

        AiClient gemini = mock(AiClient.class);
        AiClient groq = mock(AiClient.class);
        when(factory.getClient(ModelProvider.GEMINI)).thenReturn(gemini);
        when(factory.getClient(ModelProvider.GROQ)).thenReturn(groq);

        when(gemini.generateCompletion(eq(ModelProvider.GEMINI), any(), any(), any(), eq("gemini-custom-model")))
                .thenThrow(new RuntimeException("503 unavailable"));
        when(groq.generateCompletion(eq(ModelProvider.GROQ), any(), any(), any(), eq("dialogue")))
                .thenReturn("{\"interviewerReply\":\"Tell me about time complexity.\",\"advanceStage\":false}");

        AiDialogueRequest req = AiDialogueRequest.builder()
                .sessionId(10L)
                .problemSlug("two-sum")
                .questionContext("Two sum")
                .candidateExplanation("I will use a hashmap")
                .modelProvider(ModelProvider.GEMINI)
                .modelName("gemini-custom-model")
                .build();

        AiDialogueResponse resp = orchestrator.processDialogue(req);
        assertThat(resp.interviewerReply()).contains("time complexity");
        verify(gemini, times(1)).generateCompletion(eq(ModelProvider.GEMINI), any(), any(), any(), eq("gemini-custom-model"));
        verify(groq, times(1)).generateCompletion(eq(ModelProvider.GROQ), any(), any(), any(), eq("dialogue"));
    }

    @Test
    @DisplayName("FIX-07: HTTP 401 short-circuits immediately after ONE HTTP attempt and ONE egress record")
    void testFix07_UnauthorizedShortCircuitsAfterSingleAttempt() {
        AtomicInteger httpAttempts = new AtomicInteger();
        ClientHttpRequestInterceptor interceptor = (req, body, ex) -> {
            httpAttempts.incrementAndGet();
            throw new RestClientResponseException(
                    "Unauthorized", HttpStatus.UNAUTHORIZED.value(), "Unauthorized",
                    new HttpHeaders(), "{\"error\":\"invalid_api_key\"}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8
            );
        };

        AiProviderProperties props = new AiProviderProperties(Map.of(
                "groq", new AiProviderProperties.ProviderConfig(
                        "https://api.groq.com/openai/v1",
                        "llama-3.3-70b-versatile",
                        "llama-3.3-70b-versatile",
                        "llama-3.1-8b-instant",
                        "llama-3.3-70b-versatile",
                        null,
                        "bad-key",
                        List.of("llama-3.1-8b-instant"),
                        List.of("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
                )
        ));
        EgressTracker egress = mock(EgressTracker.class);
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(
                RestClient.builder().requestInterceptor(interceptor),
                props, objectMapper, egress
        );

        assertThrows(RestClientResponseException.class, () ->
                client.generateCompletion(ModelProvider.GROQ, "sys", "usr", "bad-key", "dialogue")
        );
        assertThat(httpAttempts.get()).isEqualTo(1);
        verify(egress, times(1)).recordCloudCall("GROQ");
    }

    @Test
    @DisplayName("FIX-08: yaml default model is flash-lite and GeminiClient includes thinkingConfig only when budget is set")
    void testFix08_YamlDefaultAndThinkingConfigConditional() throws Exception {
        String yaml;
        try (var is = getClass().getClassLoader().getResourceAsStream("application.yaml")) {
            assertThat(is).isNotNull();
            yaml = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(yaml).contains("GEMINI_MODEL:gemini-3.5-flash-lite");
        assertThat(yaml).contains("GEMINI_THINKING_BUDGET:");

        List<JsonNode> payloads = new ArrayList<>();
        ClientHttpRequestInterceptor interceptor = (req, body, ex) -> {
            try {
                payloads.add(objectMapper.readTree(body));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            ClientHttpResponse resp = mock(ClientHttpResponse.class);
            when(resp.getStatusCode()).thenReturn(HttpStatus.OK);
            when(resp.getHeaders()).thenReturn(new HttpHeaders());
            when(resp.getBody()).thenReturn(new ByteArrayInputStream(
                    "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]}}]}".getBytes(StandardCharsets.UTF_8)
            ));
            return resp;
        };

        AiProviderProperties props = new AiProviderProperties(Map.of(
                "gemini", new AiProviderProperties.ProviderConfig(
                        "https://generativelanguage.googleapis.com/v1beta/models/",
                        "gemini-3.5-flash-lite", null, null, null, null, "gem-key"
                )
        ));

        GeminiClient withoutBudget = new GeminiClient(
                RestClient.builder().requestInterceptor(interceptor),
                props, objectMapper, mock(EgressTracker.class), ""
        );
        withoutBudget.generateCompletion(ModelProvider.GEMINI, "s", "u", "gem-key", null);
        assertThat(payloads.get(0).path("generationConfig").has("thinkingConfig")).isFalse();

        GeminiClient withBudget = new GeminiClient(
                RestClient.builder().requestInterceptor(interceptor),
                props, objectMapper, mock(EgressTracker.class), "1024"
        );
        withBudget.generateCompletion(ModelProvider.GEMINI, "s", "u", "gem-key", null);
        assertThat(payloads.get(1).path("generationConfig").path("thinkingConfig").path("thinkingBudget").asInt())
                .isEqualTo(1024);
    }

    @Test
    @DisplayName("FIX-09: RestClientConfig defaults read timeout to 90s and honors override property")
    void testFix09_RestClientTimeoutDefaultAndOverride() {
        new ApplicationContextRunner()
                .withUserConfiguration(RestClientConfig.class)
                .run(ctx -> {
                    RestClient.Builder builder = ctx.getBean(RestClient.Builder.class);
                    SimpleClientHttpRequestFactory rf = (SimpleClientHttpRequestFactory) ReflectionTestUtils.getField(builder, "requestFactory");
                    Integer readMs = (Integer) ReflectionTestUtils.getField(rf, "readTimeout");
                    assertThat(readMs).isEqualTo(90_000);
                });

        new ApplicationContextRunner()
                .withUserConfiguration(RestClientConfig.class)
                .withPropertyValues("ai.http.read-timeout-seconds=45")
                .run(ctx -> {
                    RestClient.Builder builder = ctx.getBean(RestClient.Builder.class);
                    SimpleClientHttpRequestFactory rf = (SimpleClientHttpRequestFactory) ReflectionTestUtils.getField(builder, "requestFactory");
                    Integer readMs = (Integer) ReflectionTestUtils.getField(rf, "readTimeout");
                    assertThat(readMs).isEqualTo(45_000);
                });
    }

    @Test
    @DisplayName("FIX-13: AGENTIC_ENGINEERING and SYSTEM_TROUBLESHOOTING schemas map tracks and sum weights to 1.00")
    void testFix13_AgenticAndIncidentSchemasAndWeightSums() {
        assertThat(RubricSchema.fromTrack("AGENTIC_ENGINEERING")).isEqualTo(RubricSchema.AGENTIC_ENGINEERING);
        assertThat(RubricSchema.fromTrack("AGENTIC_WORKFLOW")).isEqualTo(RubricSchema.AGENTIC_ENGINEERING);
        assertThat(RubricSchema.fromTrack("SYSTEM_TROUBLESHOOTING")).isEqualTo(RubricSchema.SYSTEM_TROUBLESHOOTING);
        assertThat(RubricSchema.fromTrack("INCIDENT_RESPONSE")).isEqualTo(RubricSchema.SYSTEM_TROUBLESHOOTING);

        List<RubricDimension> agenticDims = RubricDimension.getDimensionsForSchema(RubricSchema.AGENTIC_ENGINEERING);
        assertThat(agenticDims).hasSize(5);
        assertThat(agenticDims.stream().mapToDouble(RubricDimension::getWeight).sum()).isCloseTo(1.00, within(1e-9));

        List<RubricDimension> incidentDims = RubricDimension.getDimensionsForSchema(RubricSchema.SYSTEM_TROUBLESHOOTING);
        assertThat(incidentDims).hasSize(5);
        assertThat(incidentDims.stream().mapToDouble(RubricDimension::getWeight).sum()).isCloseTo(1.00, within(1e-9));
    }
}
