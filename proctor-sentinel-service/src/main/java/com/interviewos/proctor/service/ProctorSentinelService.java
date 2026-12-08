package com.interviewos.proctor.service;

import com.interviewos.proctor.config.ProctorScoringProperties;
import com.interviewos.proctor.dto.RecordTelemetryRequest;
import com.interviewos.proctor.dto.TelemetrySummaryResponse;
import com.interviewos.proctor.entity.TelemetryEvent;
import com.interviewos.proctor.model.IntegrityRiskLevel;
import com.interviewos.proctor.model.TelemetryEventType;
import com.interviewos.proctor.repository.TelemetryEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProctorSentinelService {

    private final TelemetryEventRepository eventRepository;
    private final ProctorScoringProperties scoringProperties;

    @Transactional
    public TelemetrySummaryResponse.TelemetryEventResponse recordEvent(RecordTelemetryRequest request) {
        boolean flagged = isEventSuspicious(request);

        TelemetryEvent event = TelemetryEvent.builder()
                .sessionId(request.sessionId())
                .eventType(request.eventType())
                .characterCount(request.characterCount())
                .durationSeconds(request.durationSeconds())
                .metadataDetails(request.metadataDetails())
                .isFlagged(flagged)
                .build();

        TelemetryEvent saved = eventRepository.save(event);
        log.info("Recorded proctor event: {} for session {}, flagged={}", request.eventType(), request.sessionId(), flagged);

        return TelemetrySummaryResponse.TelemetryEventResponse.fromEntity(saved);
    }

    @Transactional(readOnly = true)
    public TelemetrySummaryResponse getSessionSummary(Long sessionId) {
        List<TelemetryEvent> events = eventRepository.findBySessionIdOrderByTimestampAsc(sessionId);

        int tabSwitches = 0;
        int pasteDumps = 0;
        int keystrokeBursts = 0;
        int noSpeechGaps = 0;
        int noSpeechGapPenaltyTotal = 0;
        int totalPenalty = 0;
        List<String> anomalyFlags = new ArrayList<>();

        for (TelemetryEvent e : events) {
            if (e.getEventType() == TelemetryEventType.TAB_BLUR) {
                tabSwitches++;
                totalPenalty += scoringProperties.getTabBlurPenalty();
                if (e.getDurationSeconds() != null && e.getDurationSeconds() > 10) {
                    anomalyFlags.add("Candidate was away from interview tab for " + e.getDurationSeconds() + " seconds.");
                }
            } else if (e.getEventType() == TelemetryEventType.PASTE_DUMP) {
                pasteDumps++;
                totalPenalty += scoringProperties.getPasteDumpPenalty();
                anomalyFlags.add("Instantaneous paste dump detected (" + (e.getCharacterCount() != null ? e.getCharacterCount() : ">" + scoringProperties.getPasteCharacterThreshold()) + " characters).");
            } else if (e.getEventType() == TelemetryEventType.KEYSTROKE_BURST) {
                keystrokeBursts++;
                totalPenalty += scoringProperties.getKeystrokeBurstPenalty();
                anomalyFlags.add("Unnatural high-frequency keystroke burst detected (> " + scoringProperties.getKeystrokeBurstCpmThreshold() + " CPM).");
            } else if (e.getEventType() == TelemetryEventType.NO_SPEECH_GAP) {
                noSpeechGaps++;
                if (noSpeechGapPenaltyTotal < scoringProperties.getNoSpeechGapMaxPenalty()) {
                    int penaltyToAdd = Math.min(
                            scoringProperties.getNoSpeechGapPenalty(),
                            scoringProperties.getNoSpeechGapMaxPenalty() - noSpeechGapPenaltyTotal
                    );
                    noSpeechGapPenaltyTotal += penaltyToAdd;
                    totalPenalty += penaltyToAdd;
                }
                long duration = e.getDurationSeconds() != null ? e.getDurationSeconds() : 60L;
                anomalyFlags.add("Extended absence/silence gap detected: " + duration + " seconds without candidate speech or activity.");
            } else if (e.getEventType() == TelemetryEventType.COPY_ATTEMPT) {
                // QB-59: score previously unscored integrity/lifecycle events
                totalPenalty += scoringProperties.getCopyAttemptPenalty();
                anomalyFlags.add("Clipboard copy attempt detected during proctored interview.");
            } else if (e.getEventType() == TelemetryEventType.IDLE_TIMEOUT) {
                // QB-59: score idle timeout event
                totalPenalty += scoringProperties.getIdleTimeoutPenalty();
                long duration = e.getDurationSeconds() != null ? e.getDurationSeconds() : 0L;
                anomalyFlags.add("Candidate inactivity timeout recorded" + (duration > 0 ? " (" + duration + "s)." : "."));
            } else if (e.getEventType() == TelemetryEventType.SHARE_LOST) {
                // QB-59: score screen share loss event
                totalPenalty += scoringProperties.getShareLostPenalty();
                anomalyFlags.add("Screen share interrupted or stopped during proctored interview.");
            } else if (e.getEventType() == TelemetryEventType.VERIFY_SCREEN_REJECTED) {
                // QB-59: score non-monitor screen rejection during verification
                totalPenalty += scoringProperties.getVerifyScreenRejectedPenalty();
                anomalyFlags.add("Screen verification rejected (non-entire-monitor scope attempted).");
            }
        }

        // Cap score between 0 and initial integrity score
        int finalScore = Math.max(0, scoringProperties.getInitialIntegrityScore() - totalPenalty);

        IntegrityRiskLevel riskLevel;
        String verdict;

        if (finalScore >= 85) {
            riskLevel = IntegrityRiskLevel.CLEAN;
            verdict = "High Integrity: Natural, honest interview progression observed.";
        } else if (finalScore >= 60) {
            riskLevel = IntegrityRiskLevel.SUSPICIOUS;
            verdict = "Moderate Suspicion: Multiple tab focus losses or code paste bursts spotted.";
        } else {
            riskLevel = IntegrityRiskLevel.CHEATING_FLAGGED;
            verdict = "High Cheating Risk: Significant external assistance or copy-paste code injection detected.";
        }

        List<TelemetrySummaryResponse.TelemetryEventResponse> eventResponses = events.stream()
                .map(TelemetrySummaryResponse.TelemetryEventResponse::fromEntity)
                .toList();

        return new TelemetrySummaryResponse(
                sessionId,
                finalScore,
                riskLevel,
                verdict,
                events.size(),
                tabSwitches,
                pasteDumps,
                keystrokeBursts,
                anomalyFlags,
                eventResponses
        );
    }

    private boolean isEventSuspicious(RecordTelemetryRequest req) {
        if (req.eventType() == TelemetryEventType.PASTE_DUMP && req.characterCount() != null && req.characterCount() > scoringProperties.getPasteCharacterThreshold()) {
            return true;
        }
        if (req.eventType() == TelemetryEventType.TAB_BLUR && req.durationSeconds() != null && req.durationSeconds() > 5) {
            return true;
        }
        if (req.eventType() == TelemetryEventType.NO_SPEECH_GAP && req.durationSeconds() != null && req.durationSeconds() >= scoringProperties.getNoSpeechGapThresholdSeconds()) {
            return true;
        }
        return req.eventType() == TelemetryEventType.KEYSTROKE_BURST;
    }
}