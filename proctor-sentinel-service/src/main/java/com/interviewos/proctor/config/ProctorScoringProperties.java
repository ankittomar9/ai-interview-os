package com.interviewos.proctor.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "proctor.scoring")
public class ProctorScoringProperties {

    private int initialIntegrityScore = 100;
    private int tabBlurPenalty = 5;
    private int pasteDumpPenalty = 8;
    private int pasteCharacterThreshold = 200;
    private int keystrokeBurstPenalty = 10;
    private int keystrokeBurstCpmThreshold = 800;
    private int noSpeechGapPenalty = 5;
    private int noSpeechGapMaxPenalty = 15;
    private int noSpeechGapThresholdSeconds = 60;
    // QB-59: penalties for previously unscored telemetry event types
    private int copyAttemptPenalty = 5;
    private int idleTimeoutPenalty = 5;
    private int shareLostPenalty = 8;
    private int verifyScreenRejectedPenalty = 10;
}
