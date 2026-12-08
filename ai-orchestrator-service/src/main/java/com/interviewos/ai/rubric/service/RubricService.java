package com.interviewos.ai.rubric.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.interviewos.ai.client.AiClient;
import com.interviewos.ai.client.AiClientFactory;
import com.interviewos.ai.client.ProblemCatalogClient;
import com.interviewos.ai.model.ModelProvider;
import com.interviewos.ai.rubric.dto.DimensionScore;
import com.interviewos.ai.rubric.dto.ExecutionDto;
import com.interviewos.ai.rubric.dto.RubricEvaluationRequest;
import com.interviewos.ai.rubric.dto.RubricResponse;
import com.interviewos.ai.rubric.dto.TurnDto;
import com.interviewos.ai.util.JsonCleaner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class RubricService {

    private final AiClientFactory clientFactory;
    private final ProblemCatalogClient problemCatalogClient;
    private final ObjectMapper objectMapper;
    private final com.interviewos.ai.service.EgressTracker egressTracker;
    private final com.interviewos.ai.service.ProviderStatusService providerStatusService;

    @org.springframework.beans.factory.annotation.Autowired
    public RubricService(
            AiClientFactory clientFactory,
            ProblemCatalogClient problemCatalogClient,
            ObjectMapper objectMapper,
            com.interviewos.ai.service.EgressTracker egressTracker,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            com.interviewos.ai.service.ProviderStatusService providerStatusService
    ) {
        this.clientFactory = clientFactory;
        this.problemCatalogClient = problemCatalogClient;
        this.objectMapper = objectMapper;
        this.egressTracker = egressTracker;
        this.providerStatusService = providerStatusService;
    }

    public RubricService(
            AiClientFactory clientFactory,
            ProblemCatalogClient problemCatalogClient,
            ObjectMapper objectMapper,
            com.interviewos.ai.service.EgressTracker egressTracker
    ) {
        this(clientFactory, problemCatalogClient, objectMapper, egressTracker, null);
    }

    @Value("${rubric.provider:ollama}")
    private String configuredProvider = "ollama";

    @Value("${rubric.api-key:${RUBRIC_API_KEY:}}")
    private String configuredApiKey = "";

    @Value("${rubric.timeout-seconds:25}")
    private int rubricTimeoutSeconds = 25;

    @Value("${ai.providers.groq.api-key:${GROQ_API_KEY:}}")
    private String groqApiKey = "";

    // QB-59: Gemini key for rubric cross-provider failover
    @Value("${ai.providers.gemini.api-key:${GEMINI_API_KEY:}}")
    private String geminiApiKey = "";

    @Value("${ai.rubric.allow-cloud-fallback:${rubric.allow-cloud-fallback:true}}")
    private boolean allowCloudFallback = true;

    public RubricResponse evaluateRubric(RubricEvaluationRequest request) {
        log.info("Starting qualitative rubric evaluation for problem: '{}', track: '{}', difficulty: '{}'",
                request.problemSlug(), request.track(), request.difficulty());

        ModelProvider provider = resolveProvider(configuredProvider);
        com.interviewos.ai.rubric.model.RubricSchema schema = com.interviewos.ai.rubric.model.RubricSchema.fromTrack(request.track());

        // A7: Non-local primary provider requires strict purity gate check
        if (provider != ModelProvider.OLLAMA && !allowCloudFallback) {
            log.info("☁️ Cloud fallback disabled (strict-purity mode). Primary provider '{}' is external cloud. Using deterministic scoring.", provider);
            return RubricResponse.emptyFallback(schema);
        }

        String systemInstruction = buildSystemInstruction(schema);
        String userPrompt = buildSanitizedUserPrompt(request);

        AiClient resolvedClient;
        ModelProvider effectiveProvider = provider;
        try {
            resolvedClient = clientFactory.getClient(provider);
            if (resolvedClient == null) {
                throw new IllegalStateException("No client registered for " + provider);
            }
        } catch (Exception e) {
            log.warn("⚠️ Failed to resolve AI client for rubric provider '{}': {}. Checking cloud fallback policy.",
                    provider, e.getMessage());
            if (!allowCloudFallback) {
                log.info("☁️ Cloud fallback disabled (strict-purity mode). Using deterministic scoring.");
                return RubricResponse.emptyFallback(schema);
            }
            // QB-59: try GROQ (if not failed primary) then GEMINI cross-provider fallback before deterministic
            if (provider != ModelProvider.GROQ) {
                try {
                    resolvedClient = clientFactory.getClient(ModelProvider.GROQ);
                    if (resolvedClient != null) {
                        effectiveProvider = ModelProvider.GROQ;
                        egressTracker.recordCloudCall("GROQ_RUBRIC_FALLBACK");
                    } else {
                        resolvedClient = null;
                    }
                } catch (Exception groqResolveErr) {
                    resolvedClient = null;
                }
            } else {
                resolvedClient = null;
            }
            if (resolvedClient == null) {
                RubricResponse geminiRes = tryGeminiRubricFallback(schema, systemInstruction, userPrompt, request);
                return geminiRes != null ? geminiRes : RubricResponse.emptyFallback(schema);
            }
        }
        final AiClient client = resolvedClient;
        final ModelProvider activeProvider = effectiveProvider;

        try {
            String rawResponse;
            if (activeProvider == ModelProvider.OLLAMA) {
                try {
                    log.info("Evaluating rubric with Ollama (local, timeout: {}s)...", rubricTimeoutSeconds);
                    rawResponse = CompletableFuture.supplyAsync(() -> client.generateCompletion(
                            ModelProvider.OLLAMA,
                            systemInstruction,
                            userPrompt,
                            configuredApiKey,
                            "eval"
                    )).get(rubricTimeoutSeconds, TimeUnit.SECONDS);
                } catch (Exception e) {
                    log.warn("⚠️ Ollama rubric timeout or failure ({}), checking cloud fallback policy", e.getMessage());
                    if (!allowCloudFallback) {
                        log.info("☁️ Cloud fallback disabled (strict-purity mode). Using deterministic scoring.");
                        return RubricResponse.emptyFallback(schema);
                    }
                    try {
                        log.info("☁️ Rubric degraded to cloud (Groq fallback). Recording egress.");
                        egressTracker.recordCloudCall("GROQ_RUBRIC_FALLBACK");
                        AiClient groqClient = clientFactory.getClient(ModelProvider.GROQ);
                        String effectiveGroqKey = (groqApiKey != null && !groqApiKey.isBlank()) ? groqApiKey : configuredApiKey;
                        rawResponse = executeGroqWithHonestRetry(groqClient, systemInstruction, userPrompt, effectiveGroqKey);
                    } catch (Exception groqErr) {
                        log.error("Groq fallback also failed: {}", groqErr.getMessage());
                        // QB-59: attempt GEMINI failover if key resolvable before deterministic fallback
                        RubricResponse geminiRes = tryGeminiRubricFallback(schema, systemInstruction, userPrompt, request);
                        return geminiRes != null ? geminiRes : RubricResponse.emptyFallback(schema);
                    }
                }
            } else {
                // QB-59: removed pre-dispatch egressTracker.recordCloudCall; AiClient records per real HTTP attempt
                if (activeProvider == ModelProvider.GROQ) {
                    rawResponse = executeGroqWithHonestRetry(client, systemInstruction, userPrompt, configuredApiKey);
                } else {
                    rawResponse = client.generateCompletion(
                            activeProvider,
                            systemInstruction,
                            userPrompt,
                            configuredApiKey,
                            "eval"
                    );
                }
            }

            RubricResponse parsedRes = parseAndBuildRubricResponse(rawResponse, schema, request);
            if (parsedRes != null) {
                return parsedRes;
            }
            if (activeProvider != ModelProvider.GEMINI && allowCloudFallback) {
                RubricResponse geminiRes = tryGeminiRubricFallback(schema, systemInstruction, userPrompt, request);
                if (geminiRes != null) return geminiRes;
            }
            return RubricResponse.emptyFallback(schema);
        } catch (Exception e) {
            log.warn("⚠️ Failed to generate/parse LLM rubric with provider '{}': {}. Checking fallback.",
                    activeProvider, e.getMessage());
            // QB-59: cross-provider failover to GEMINI when primary call fails
            if (activeProvider != ModelProvider.GEMINI && allowCloudFallback) {
                RubricResponse geminiRes = tryGeminiRubricFallback(schema, systemInstruction, userPrompt, request);
                if (geminiRes != null) return geminiRes;
            }
            return RubricResponse.emptyFallback(schema);
        }
    }

    private RubricResponse tryGeminiRubricFallback(
            com.interviewos.ai.rubric.model.RubricSchema schema,
            String systemInstruction,
            String userPrompt,
            RubricEvaluationRequest request
    ) {
        if (!allowCloudFallback) {
            return null;
        }
        String key = resolveGeminiApiKey();
        if (key == null) {
            return null;
        }
        try {
            AiClient geminiClient = clientFactory.getClient(ModelProvider.GEMINI);
            if (geminiClient == null) {
                return null;
            }
            log.info("QB-59: Rubric failing over to GEMINI (key resolved)");
            egressTracker.recordCloudCall("GEMINI_RUBRIC_FALLBACK");
            String raw = geminiClient.generateCompletion(
                    ModelProvider.GEMINI,
                    systemInstruction,
                    userPrompt,
                    key,
                    "eval"
            );
            return parseAndBuildRubricResponse(raw, schema, request);
        } catch (Exception geminiErr) {
            log.warn("QB-59: GEMINI rubric failover attempt failed: {}", geminiErr.getMessage());
            return null;
        }
    }

    private RubricResponse parseAndBuildRubricResponse(
            String rawResponse,
            com.interviewos.ai.rubric.model.RubricSchema schema,
            RubricEvaluationRequest request
    ) throws Exception {
        String cleanJson = JsonCleaner.extractPureJson(rawResponse);
        LlmRubricPayload parsed = objectMapper.readValue(cleanJson, LlmRubricPayload.class);
        if (parsed == null || parsed.dimensions == null || parsed.dimensions.isEmpty()) {
            log.warn("⚠️ LLM rubric response parsed to empty structure.");
            return null;
        }
        List<DimensionScore> validatedDims = validateAndSanitizeDimensionQuotes(parsed.dimensions, request.transcript());
        return new RubricResponse(
                validatedDims,
                parsed.strengths != null ? parsed.strengths : List.of(),
                parsed.weaknesses != null ? parsed.weaknesses : List.of(),
                parsed.studyPlan != null ? parsed.studyPlan : List.of(),
                parsed.executiveSummary != null ? parsed.executiveSummary : "",
                true
        );
    }

    private String resolveGeminiApiKey() {
        if (geminiApiKey != null && !geminiApiKey.isBlank()) {
            return geminiApiKey.trim();
        }
        String envPrimary = System.getenv("GEMINI_API_KEY");
        if (envPrimary != null && !envPrimary.isBlank()) {
            return envPrimary.trim();
        }
        String envAlt = System.getenv("GEMINI_KEY");
        if (envAlt != null && !envAlt.isBlank()) {
            return envAlt.trim();
        }
        return null;
    }

    public static boolean isFallbackInterviewerTurn(TurnDto turn) {
        if (turn == null || !"AI".equalsIgnoreCase(turn.role())) return false;
        if (turn.metadata() != null) {
            String gen = turn.metadata().get("generator");
            if ("DETERMINISTIC_FALLBACK".equalsIgnoreCase(gen) || "OFFLINE_COACH".equalsIgnoreCase(gen)) {
                return true;
            }
            if ("true".equalsIgnoreCase(turn.metadata().get("offlineFallback"))
                    || "true".equalsIgnoreCase(turn.metadata().get("error"))) {
                return true;
            }
        }
        String c = turn.content() != null ? turn.content() : "";
        return c.contains("scaled to 10M records")
                || c.contains("How does your solution handle scale or boundary conditions?");
    }

    public static List<DimensionScore> validateAndSanitizeDimensionQuotes(
            List<DimensionScore> dimensions,
            List<TurnDto> transcript
    ) {
        if (dimensions == null) return List.of();
        StringBuilder normTranscriptSb = new StringBuilder();
        if (transcript != null) {
            for (TurnDto t : transcript) {
                if (t != null && t.content() != null) {
                    normTranscriptSb.append(" ").append(normalizeForQuoteMatch(t.content()));
                }
            }
        }
        String normTranscript = normTranscriptSb.toString();
        String sanctionedNoEvidence = "No observable evidence in transcript.";

        List<DimensionScore> result = new ArrayList<>(dimensions.size());
        java.util.regex.Pattern quotePattern = java.util.regex.Pattern.compile("['\"“”‘’]([^'\"“”‘’]{5,})['\"“”‘’]");

        for (DimensionScore dim : dimensions) {
            if (dim == null) continue;
            String ev = dim.evidence() != null ? dim.evidence().trim() : sanctionedNoEvidence;
            String rat = dim.rationale() != null ? dim.rationale().trim() : "";

            // 1. Validate any quoted substring or prompt-footer leak inside evidence against transcript
            boolean fabricatedInEvidence = ev.toLowerCase(java.util.Locale.ROOT).contains("no code submitted");
            java.util.regex.Matcher evMatcher = quotePattern.matcher(ev);
            while (evMatcher.find()) {
                String quoted = evMatcher.group(1);
                String normQ = normalizeForQuoteMatch(quoted);
                if (!normQ.isEmpty() && !matchesTranscriptNgram(normQ, normTranscript)) {
                    fabricatedInEvidence = true;
                    break;
                }
            }
            if (fabricatedInEvidence) {
                ev = sanctionedNoEvidence;
            }

            // 2. Validate and surgically replace quoted substrings inside rationale against transcript
            if (rat.toLowerCase(java.util.Locale.ROOT).contains("no code submitted")) {
                rat = rat.replaceAll("(?i)The transcript explicitly states:\\s*['\"“”‘’][^'\"“”‘’]+['\"“”‘’]\\.?\\s*",
                        "No code submission was recorded in the session transcript. ");
            }

            java.util.regex.Matcher m = quotePattern.matcher(rat);
            StringBuilder sanitizedRat = new StringBuilder();
            int lastIndex = 0;
            while (m.find()) {
                sanitizedRat.append(rat, lastIndex, m.start());
                String quoted = m.group(1);
                String normQ = normalizeForQuoteMatch(quoted);
                boolean isFabricated = quoted.toLowerCase(java.util.Locale.ROOT).contains("no code submitted")
                        || (!normQ.isEmpty() && !matchesTranscriptNgram(normQ, normTranscript));

                if (isFabricated) {
                    // Check if this fabricated quote starts a sentence to preserve casing
                    boolean isStartOfSentence = true;
                    for (int i = sanitizedRat.length() - 1; i >= 0; i--) {
                        char c = sanitizedRat.charAt(i);
                        if (Character.isWhitespace(c)) continue;
                        isStartOfSentence = (c == '.' || c == '!' || c == '?');
                        break;
                    }
                    String replacement = isStartOfSentence
                            ? "No observable evidence in transcript"
                            : "no observable evidence in transcript";
                    sanitizedRat.append(replacement);
                } else {
                    // Verified quote: keep byte-identical including the surrounding quotes
                    sanitizedRat.append(m.group(0));
                }
                lastIndex = m.end();
            }
            sanitizedRat.append(rat.substring(lastIndex));
            rat = sanitizedRat.toString().trim();

            result.add(new DimensionScore(dim.dimension(), dim.score(), rat, ev));
        }
        return result;
    }

    private static String normalizeForQuoteMatch(String s) {
        if (s == null) return "";
        return s.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static boolean matchesTranscriptNgram(String normQuote, String normTranscript) {
        if (normQuote.isEmpty() || normTranscript.isEmpty()) return false;
        if (normTranscript.contains(normQuote)) return true;
        String[] words = normQuote.split(" ");
        if (words.length < 4) return false;
        int window = Math.min(5, words.length);
        for (int i = 0; i <= words.length - window; i++) {
            String ngram = String.join(" ", java.util.Arrays.copyOfRange(words, i, i + window));
            if (normTranscript.contains(ngram)) {
                return true;
            }
        }
        return false;
    }

    private String buildSanitizedUserPrompt(RubricEvaluationRequest req) {
        StringBuilder sb = new StringBuilder();
        sb.append("Challenge: ").append(req.problemSlug()).append("\n");
        sb.append("Track: ").append(req.track()).append(" | Difficulty: ").append(req.difficulty()).append("\n\n");
        sb.append("Canonical Problem Statement:\n").append(req.problemStatement()).append("\n\n");

        // Grounding with Question Bank specific rubric checkpoints
        if (req.problemSlug() != null && !req.problemSlug().isBlank()) {
            try {
                Optional<ProblemCatalogClient.QuestionFullDetail> detailOpt = problemCatalogClient.getFullQuestionDetail(req.problemSlug());
                if (detailOpt.isPresent()) {
                    var detail = detailOpt.get();
                    if (detail.interviewerNotes() != null && detail.interviewerNotes().rubricCheckpoints() != null && !detail.interviewerNotes().rubricCheckpoints().isEmpty()) {
                        sb.append("Target Problem Rubric Checkpoints (Observe these specific behaviors):\n");
                        for (String cp : detail.interviewerNotes().rubricCheckpoints()) {
                            sb.append("- ").append(cp).append("\n");
                        }
                        sb.append("\n");
                    }
                }
            } catch (Exception ignored) {}
        }

        // Coaching Signals computed deterministically from transcript metadata
        String coachingSignals = computeCoachingSignals(req.transcript(), req.executions());
        if (coachingSignals != null) {
            sb.append(coachingSignals).append("\n");
        }

        sb.append("Sandbox Execution Summary:\n");
        if (req.executions() != null && !req.executions().isEmpty()) {
            req.executions().forEach(e -> sb.append(String.format("- Run: %d/%d tests passed (%s) in %.1fms (Memory: %.1fMB)\n",
                    e.passedTests(), e.totalTests(), e.status(), e.executionTimeMs(), e.memoryUsedMb())));
        } else {
            sb.append("- No sandbox code executions recorded.\n");
        }
        sb.append("\n");

        sb.append("Candidate Transcript Audit Turns:\n");
        List<TurnDto> transcript = req.transcript() != null ? req.transcript() : List.of();
        List<String> codeSnippets = new ArrayList<>();

        for (int i = 0; i < transcript.size(); i++) {
            TurnDto turn = transcript.get(i);
            if (isFallbackInterviewerTurn(turn)) {
                // V5-04: Exclude fallback interviewer turns so candidates are never graded against canned outage probes
                continue;
            }
            String role = turn.role() != null ? turn.role() : "UNKNOWN";
            String content = turn.content() != null ? turn.content() : "";

            // Truncate AI turns to 300 characters
            if ("AI".equalsIgnoreCase(role) && content.length() > 300) {
                content = content.substring(0, 300) + "... [truncated]";
            }

            sb.append(String.format("[Turn #%d | %s | %s]: %s\n", i + 1, role, turn.messageType(), content));

            if (turn.codeSnippet() != null && !turn.codeSnippet().isBlank()) {
                codeSnippets.add(turn.codeSnippet());
            }
        }
        sb.append("\n");

        sb.append("Final Submitted Code (Language: ").append(req.language() != null ? req.language() : "java").append("):\n");
        if (req.finalCode() != null && !req.finalCode().isBlank()) {
            sb.append(req.finalCode()).append("\n");
        } else if (!codeSnippets.isEmpty()) {
            sb.append(codeSnippets.get(codeSnippets.size() - 1)).append("\n");
        } else {
            sb.append("// [NONE]\n");
        }

        // Hard cap total prompt length to ~12,000 characters to ensure deterministic context processing
        String prompt = sb.toString();
        if (prompt.length() > 12000) {
            prompt = prompt.substring(0, 12000) + "\n... [Remaining transcript truncated for token safety]";
        }
        return prompt;
    }

    String computeCoachingSignals(List<TurnDto> transcript, List<ExecutionDto> executions) {
        if (transcript == null || transcript.isEmpty()) return null;

        List<String> intentSequence = new ArrayList<>();
        int hintEpisodes = 0;
        int stuckEpisodes = 0;

        for (TurnDto turn : transcript) {
            if (turn.metadata() != null) {
                String intent = turn.metadata().get("detectedIntent");
                if (intent != null && !intent.isBlank()) {
                    intentSequence.add(intent.trim());
                    if ("STUCK".equalsIgnoreCase(intent.trim())) {
                        stuckEpisodes++;
                    }
                }
                String action = turn.metadata().get("recommendedAction");
                if ("OFFER_HINT".equalsIgnoreCase(action)) {
                    hintEpisodes++;
                }
            }
        }

        if (intentSequence.isEmpty() && hintEpisodes == 0 && stuckEpisodes == 0) {
            return null; // No metadata recorded
        }

        boolean recovery = false;
        if (stuckEpisodes > 0 && executions != null) {
            recovery = executions.stream().anyMatch(e -> "PASSED".equalsIgnoreCase(e.status()) || (e.totalTests() > 0 && e.passedTests() == e.totalTests()));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Coaching Signals:\n");
        sb.append("- Intent Sequence: ").append(intentSequence.isEmpty() ? "None recorded" : String.join(" -> ", intentSequence)).append("\n");
        sb.append("- Hint Episodes Count: ").append(hintEpisodes).append("\n");
        sb.append("- Stuck Episodes Count: ").append(stuckEpisodes).append("\n");
        if (stuckEpisodes > 0) {
            sb.append("- Recovery after being stuck (Passed execution later): ").append(recovery ? "true" : "false").append("\n");
        }
        return sb.toString();
    }

    private String buildSystemInstruction(com.interviewos.ai.rubric.model.RubricSchema schema) {
        List<com.interviewos.ai.rubric.model.RubricDimension> dimensions = com.interviewos.ai.rubric.model.RubricDimension.getDimensionsForSchema(schema);
        StringBuilder dimList = new StringBuilder();
        StringBuilder jsonDims = new StringBuilder();

        for (int i = 0; i < dimensions.size(); i++) {
            com.interviewos.ai.rubric.model.RubricDimension d = dimensions.get(i);
            dimList.append(String.format("%d. %s (weight: %.0f%%) — %s\n", (i + 1), d.name(), d.getWeight() * 100, d.getDescription()));
            jsonDims.append(String.format("    { \"dimension\": \"%s\", \"score\": 80, \"rationale\": \"...\", \"evidence\": \"...\" }%s\n",
                    d.name(), (i < dimensions.size() - 1 ? "," : "")));
        }

        return String.format("""
                You are Mickey, a Principal Software Engineer and Bar Raiser conducting a comprehensive, objective technical assessment evaluation.
                You must evaluate the candidate across EXACTLY these 5 dimensions in strict order for track %s:
                %s
                SCORING ANCHORS:
                - 0–40 (Weak): Missing, incorrect, or counter-productive.
                - 40–70 (Adequate): Partially correct or standard with minor gaps.
                - 70–100 (Strong): Thorough, idiomatic, and rigorously justified.

                CRITICAL RULES:
                1. Every dimension score MUST carry an "evidence" field with a VERBATIM quote from the candidate transcript.
                2. If no observable evidence exists in the transcript for a dimension, the score MUST be <= 50 and evidence MUST be exactly "No observable evidence in transcript.".
                3. In communication and problem-solving rationales, consider candidate persistence, responsiveness to hints, and recovery from stuck states if present in Coaching Signals.
                4. "studyPlan" MUST contain exactly 7 high-impact, actionable daily drills specifically addressing the TWO WEAKEST scored dimensions.
                5. Return ONLY a valid, raw JSON object matching the schema below with NO conversational preamble or markdown backticks:

                {
                  "dimensions": [
                %s
                  ],
                  "strengths": ["Strength 1...", "Strength 2...", "Strength 3..."],
                  "weaknesses": ["Improvement Area 1...", "Improvement Area 2...", "Improvement Area 3..."],
                  "studyPlan": [
                    "Day 1: ...",
                    "Day 2: ...",
                    "Day 3: ...",
                    "Day 4: ...",
                    "Day 5: ...",
                    "Day 6: ...",
                    "Day 7: ..."
                  ],
                  "executiveSummary": "Comprehensive summary highlighting candidate engineering maturity, track-specific strengths, and final hiring recommendation rationale."
                }
                """, schema.name(), dimList.toString(), jsonDims.toString());
    }

    private ModelProvider resolveProvider(String providerStr) {
        if (providerStr == null) return ModelProvider.OLLAMA;
        try {
            return ModelProvider.valueOf(providerStr.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return ModelProvider.OLLAMA;
        }
    }

    private String executeGroqWithHonestRetry(AiClient groqClient, String systemInstruction, String userPrompt, String apiKey) throws Exception {
        try {
            return groqClient.generateCompletion(ModelProvider.GROQ, systemInstruction, userPrompt, apiKey, "eval");
        } catch (Exception e) {
            if (is400Error(e)) {
                log.warn("⚠️ Groq rubric returned HTTP 400 (bad request / model error). Retrying once with corrected model 'openai/gpt-oss-20b'...");
                try {
                    return groqClient.generateCompletion(ModelProvider.GROQ, systemInstruction, userPrompt, apiKey, "openai/gpt-oss-20b");
                } catch (Exception retryEx) {
                    log.error("⚠️ Groq rubric retry also failed with {}. Surfacing Groq as DEGRADED in ProviderStatus.", retryEx.getMessage());
                    if (providerStatusService != null) {
                        providerStatusService.recordOutcome(ModelProvider.GROQ, "DEGRADED", 400);
                    }
                    throw retryEx;
                }
            }
            throw e;
        }
    }

    private boolean is400Error(Throwable t) {
        if (t == null) return false;
        if (t instanceof org.springframework.web.client.RestClientResponseException rce && rce.getStatusCode().value() == 400) {
            return true;
        }
        String msg = t.getMessage();
        return msg != null && (msg.contains("400") || msg.toLowerCase().contains("bad request"));
    }

    private record LlmRubricPayload(
            List<DimensionScore> dimensions,
            List<String> strengths,
            List<String> weaknesses,
            List<String> studyPlan,
            String executiveSummary
    ) {}
}
