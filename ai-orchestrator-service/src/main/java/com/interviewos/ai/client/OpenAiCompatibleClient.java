package com.interviewos.ai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.interviewos.ai.config.AiProviderProperties;
import com.interviewos.ai.model.ModelProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Adapter for all OpenAI-compatible API providers (Groq, OpenAI, Qwen, GLM, Kimi, DeepSeek).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpenAiCompatibleClient implements AiClient {

    private final RestClient.Builder restClientBuilder;
    private final AiProviderProperties providerProperties;
    private final ObjectMapper objectMapper;
    private final com.interviewos.ai.service.EgressTracker egressTracker;

    private static final Set<ModelProvider> SUPPORTED_PROVIDERS = Set.of(
            ModelProvider.GROQ,
            ModelProvider.OPENAI,
            ModelProvider.QWEN,
            ModelProvider.GLM,
            ModelProvider.KIMI,
            ModelProvider.DEEPSEEK
    );

    @Override
    public boolean supports(ModelProvider provider) {
        return SUPPORTED_PROVIDERS.contains(provider);
    }

    @Override
    public String generateCompletion(
            ModelProvider provider,
            String systemInstruction,
            String userPrompt,
            String apiKey,
            String customModel
    ) {
        return generateCompletionWithVision(provider, systemInstruction, userPrompt, null, null, apiKey, customModel);
    }

    @Override
    public String generateCompletionWithVision(
            ModelProvider provider,
            String systemInstruction,
            String userPrompt,
            byte[] imageBytes,
            String mimeType,
            String apiKey,
            String customModel
    ) {
        AiProviderProperties.ProviderConfig config = providerProperties.getConfigFor(provider);
        String endpoint = (config != null && config.endpoint() != null && !config.endpoint().isBlank())
                ? config.endpoint()
                : (provider == ModelProvider.OPENAI ? "https://api.openai.com/v1/chat/completions" : "https://api.groq.com/openai/v1/chat/completions");

        if (!endpoint.endsWith("/chat/completions")) {
            endpoint = endpoint.endsWith("/") ? endpoint + "chat/completions" : endpoint + "/chat/completions";
        }

        String effectiveKey = (apiKey != null && !apiKey.isBlank()) ? apiKey : resolveEnvApiKey(provider);

        if (effectiveKey == null || effectiveKey.isBlank()) {
            throw new IllegalArgumentException("API Key is required for provider: " + provider);
        }

        List<String> modelCandidates;
        if (provider == ModelProvider.GROQ) {
            String resolvedFromConfig = config != null ? config.getEffectiveModelFor(customModel) : null;
            String fallbackDefault = (config != null && config.defaultModel() != null && !isTaskKeyword(config.defaultModel()))
                    ? config.defaultModel()
                    : "openai/gpt-oss-120b";
            String requested = (resolvedFromConfig != null && !resolvedFromConfig.isBlank() && !isTaskKeyword(resolvedFromConfig))
                    ? resolvedFromConfig
                    : ((customModel != null && !customModel.isBlank() && !isTaskKeyword(customModel))
                            ? customModel
                            : fallbackDefault);
            // QB-59: reject foreign/unlisted model names (e.g. gemini-*) against GROQ allowedModels
            if (config != null && config.allowedModels() != null && !config.allowedModels().isEmpty()
                    && !config.allowedModels().contains(requested)) {
                log.warn("QB-59: Requested GROQ model '{}' not in allowedModels; falling back to '{}'", requested, fallbackDefault);
                requested = fallbackDefault;
            }

            List<String> rawFallbacks = (config != null && config.fallbackModels() != null)
                    ? config.fallbackModels()
                    : List.of();
            List<String> list = new java.util.ArrayList<>();
            list.add(requested);
            for (String fb : rawFallbacks) {
                if (fb != null && !fb.isBlank()) {
                    for (String part : fb.split(",")) {
                        String clean = part.trim();
                        if (!clean.isEmpty() && !isTaskKeyword(clean) && !list.contains(clean)) {
                            list.add(clean);
                        }
                    }
                }
            }
            modelCandidates = list;
            log.info("provider=GROQ model={}", requested);
            log.info("🎯 GROQ Model Routing — Task/Requested: '{}', Effective Model: '{}', Fallback Chain: {}",
                    customModel != null ? customModel : "default", requested, modelCandidates);
        } else {
            String resolvedFromConfig = config != null ? config.getEffectiveModelFor(customModel) : null;
            String requested = (resolvedFromConfig != null && !resolvedFromConfig.isBlank() && !isTaskKeyword(resolvedFromConfig))
                    ? resolvedFromConfig
                    : ((customModel != null && !customModel.isBlank() && !isTaskKeyword(customModel))
                            ? customModel
                            : (config != null && config.defaultModel() != null && !isTaskKeyword(config.defaultModel())
                                    ? config.defaultModel()
                                    : "gpt-4o"));
            modelCandidates = List.of(requested);
            log.info("🎯 {} Model Routing — Task/Requested: '{}', Effective Model: '{}'",
                    provider, customModel != null ? customModel : "default", requested);
        }

        Object userContent;
        if (provider == ModelProvider.OPENAI && imageBytes != null && imageBytes.length > 0) {
            String actualMime = (mimeType != null && !mimeType.isBlank()) ? mimeType : "image/png";
            String base64Data = Base64.getEncoder().encodeToString(imageBytes);
            userContent = List.of(
                    Map.of("type", "text", "text", userPrompt),
                    Map.of("type", "image_url", "image_url", Map.of(
                            "url", "data:" + actualMime + ";base64," + base64Data
                    ))
            );
        } else {
            userContent = userPrompt;
        }

        RestClient restClient = restClientBuilder.build();
        Exception lastException = null;

        for (String targetModel : modelCandidates) {
            try {
                log.info("Dispatching prompt to OpenAI-compatible provider: {} using model: {} (vision: {})", provider, targetModel, imageBytes != null);

                // Build standard chat completions payload
                Map<String, Object> requestPayload = Map.of(
                        "model", targetModel,
                        "messages", List.of(
                                Map.of("role", "system", "content", systemInstruction),
                                Map.of("role", "user", "content", userContent)
                        ),
                        "temperature", 0.3
                );

                egressTracker.recordCloudCall(provider.name());
                String rawResponse = restClient.post()
                        .uri(endpoint)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + effectiveKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(requestPayload)
                        .retrieve()
                        .body(String.class);

                return extractContentFromChatCompletion(provider, rawResponse);
            } catch (RestClientResponseException rce) {
                lastException = rce;
                int status = rce.getStatusCode().value();
                // QB-59: 401/403 invalid/unauthorized key — abort candidate loop immediately
                if (status == 401 || status == 403) {
                    log.warn("QB-59: Provider {} returned HTTP {}; aborting fallback model loop.", provider, status);
                    throw rce;
                }
                log.warn("⚠️ Provider {} model '{}' execution notice: {}. Trying next fallback model if available...", provider, targetModel, rce.getMessage());
            } catch (Exception e) {
                lastException = e;
                log.warn("⚠️ Provider {} model '{}' execution notice: {}. Trying next fallback model if available...", provider, targetModel, e.getMessage());
            }
        }

        throw new RuntimeException("All model attempts failed for provider: " + provider, lastException);
    }

    private String resolveEnvApiKey(ModelProvider provider) {
        try {
            AiProviderProperties.ProviderConfig config = providerProperties.getConfigFor(provider);
            if (config != null && config.apiKey() != null && !config.apiKey().isBlank()) {
                return config.apiKey().trim();
            }
        } catch (Exception ignored) {}

        String envKeyName = provider.name().toUpperCase() + "_API_KEY";
        String envVal = System.getenv(envKeyName);
        if (envVal != null && !envVal.isBlank()) return envVal.trim();
        String altVal = System.getenv(provider.name().toUpperCase() + "_KEY");
        if (altVal != null && !altVal.isBlank()) return altVal.trim();

        if (provider == ModelProvider.GROQ) {
            String groqKey = System.getenv("GROQ_API_KEY");
            if (groqKey != null && !groqKey.isBlank()) return groqKey.trim();
        }

        return null;
    }

    private String extractContentFromChatCompletion(ModelProvider provider, String rawResponse) {
        try {
            JsonNode root = objectMapper.readTree(rawResponse);
            return root.path("choices").get(0).path("message").path("content").asText();
        } catch (Exception e) {
            log.error("Failed to parse OpenAI-compatible response from {}: {}", provider, rawResponse, e);
            throw new RuntimeException("Error parsing AI response from " + provider, e);
        }
    }

    private static boolean isTaskKeyword(String s) {
        if (s == null) return true;
        String lower = s.trim().toLowerCase();
        return lower.equals("dialogue") || lower.equals("conversation")
                || lower.equals("fast") || lower.equals("hints") || lower.equals("intent")
                || lower.equals("eval") || lower.equals("rubric") || lower.equals("report")
                || lower.equals("stt") || lower.equals("default");
    }
}