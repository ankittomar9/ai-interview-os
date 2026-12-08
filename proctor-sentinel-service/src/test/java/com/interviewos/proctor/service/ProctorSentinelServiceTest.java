package com.interviewos.proctor.service;

import com.interviewos.proctor.config.ProctorScoringProperties;
import com.interviewos.proctor.dto.RecordTelemetryRequest;
import com.interviewos.proctor.dto.TelemetrySummaryResponse;
import com.interviewos.proctor.entity.TelemetryEvent;
import com.interviewos.proctor.model.IntegrityRiskLevel;
import com.interviewos.proctor.model.TelemetryEventType;
import com.interviewos.proctor.repository.TelemetryEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProctorSentinelServiceTest {

    @Mock
    private TelemetryEventRepository eventRepository;

    private ProctorScoringProperties scoringProperties;
    private ProctorSentinelService proctorService;

    @BeforeEach
    void setUp() {
        scoringProperties = new ProctorScoringProperties();
        proctorService = new ProctorSentinelService(eventRepository, scoringProperties);
    }

    private TelemetryEvent createEvent(Long id, Long sessionId, TelemetryEventType type, Integer chars, Long duration, boolean flagged) {
        return TelemetryEvent.builder()
                .id(id)
                .sessionId(sessionId)
                .eventType(type)
                .characterCount(chars)
                .durationSeconds(duration)
                .metadataDetails("test event")
                .isFlagged(flagged)
                .timestamp(Instant.now())
                .build();
    }

    @Test
    @DisplayName("D7.1 / QB-59 FIX-12: Neutral/positive lifecycle types produce integrityScore 100, tabSwitches 0, and CLEAN verdict")
    void testLifecycleTypesProduceCleanScore() {
        Long sessionId = 1L;
        TelemetryEventType[] lifecycleTypes = {
                TelemetryEventType.VERIFY_CAMERA_OK,
                TelemetryEventType.VERIFY_MIC_OK,
                TelemetryEventType.VERIFY_SCREEN_OK,
                TelemetryEventType.SHARE_RESTORED,
                TelemetryEventType.SECONDARY_CAMERA_CONNECTED,
                TelemetryEventType.SINGLE_CAMERA_ACKNOWLEDGED
        };

        List<TelemetryEvent> events = new ArrayList<>();
        long id = 1;
        for (TelemetryEventType type : lifecycleTypes) {
            events.add(createEvent(id++, sessionId, type, null, 15L, false));
        }

        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(events);

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);

        assertEquals(100, summary.integrityScore());
        assertEquals(0, summary.tabSwitchCount());
        assertEquals(0, summary.pasteDumpCount());
        assertEquals(0, summary.keystrokeBurstCount());
        assertEquals(IntegrityRiskLevel.CLEAN, summary.riskLevel());
        assertTrue(summary.anomalyFlags().isEmpty());
        assertEquals(6, summary.totalEventsCount());
    }

    @Test
    @DisplayName("D7.2: Genuine TAB_BLUR with duration > 10 applies penalty 5, increments tabSwitchCount, and adds anomaly flag")
    void testGenuineTabBlurPenalizedAndFlagged() {
        Long sessionId = 2L;

        // Verify recordEvent flags TAB_BLUR with duration > 5
        RecordTelemetryRequest request = new RecordTelemetryRequest(sessionId, TelemetryEventType.TAB_BLUR, null, 30L, "switched tab");
        when(eventRepository.save(any(TelemetryEvent.class))).thenAnswer(invocation -> {
            TelemetryEvent ev = invocation.getArgument(0);
            ev.setId(10L);
            return ev;
        });

        TelemetrySummaryResponse.TelemetryEventResponse recordResponse = proctorService.recordEvent(request);
        assertTrue(recordResponse.isFlagged());

        // Verify getSessionSummary penalty & anomaly
        TelemetryEvent blurEvent = createEvent(10L, sessionId, TelemetryEventType.TAB_BLUR, null, 30L, true);
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(List.of(blurEvent));

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);
        assertEquals(95, summary.integrityScore());
        assertEquals(1, summary.tabSwitchCount());
        assertEquals(1, summary.anomalyFlags().size());
        assertTrue(summary.anomalyFlags().get(0).contains("30 seconds"));
    }

    @Test
    @DisplayName("D7.3: PASTE_DUMP with characterCount > 200 applies penalty 8 and adds anomaly flag")
    void testPasteDumpPenalizedAndFlagged() {
        Long sessionId = 3L;

        RecordTelemetryRequest request = new RecordTelemetryRequest(sessionId, TelemetryEventType.PASTE_DUMP, 500, null, "pasted block");
        when(eventRepository.save(any(TelemetryEvent.class))).thenAnswer(invocation -> {
            TelemetryEvent ev = invocation.getArgument(0);
            ev.setId(20L);
            return ev;
        });

        TelemetrySummaryResponse.TelemetryEventResponse recordResponse = proctorService.recordEvent(request);
        assertTrue(recordResponse.isFlagged());

        TelemetryEvent pasteEvent = createEvent(20L, sessionId, TelemetryEventType.PASTE_DUMP, 500, null, true);
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(List.of(pasteEvent));

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);
        assertEquals(92, summary.integrityScore());
        assertEquals(1, summary.pasteDumpCount());
        assertEquals(1, summary.anomalyFlags().size());
        assertTrue(summary.anomalyFlags().get(0).contains("500 characters"));
    }

    @Test
    @DisplayName("D7.4: Penalties accumulate and score caps at 0 with CHEATING_FLAGGED verdict")
    void testScoreCapsAtZero() {
        Long sessionId = 4L;
        List<TelemetryEvent> events = new ArrayList<>();
        // 25 tab blur events: 25 * 5 = 125 penalty (exceeds initial 100)
        for (int i = 0; i < 25; i++) {
            events.add(createEvent((long) i, sessionId, TelemetryEventType.TAB_BLUR, null, 2L, false));
        }

        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(events);

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);
        assertEquals(0, summary.integrityScore());
        assertEquals(IntegrityRiskLevel.CHEATING_FLAGGED, summary.riskLevel());
        assertTrue(summary.integrityVerdict().contains("High Cheating Risk"));
    }

    @Test
    @DisplayName("D7.5: Verdict boundaries at 85 CLEAN, 84 SUSPICIOUS, 60 SUSPICIOUS, 59 CHEATING_FLAGGED")
    void testVerdictBoundaries() {
        Long sessionId = 5L;

        // Boundary 85: 3 TAB_BLUR (3 * 5 = 15 penalty -> 85)
        List<TelemetryEvent> score85Events = List.of(
                createEvent(1L, sessionId, TelemetryEventType.TAB_BLUR, null, 2L, false),
                createEvent(2L, sessionId, TelemetryEventType.TAB_BLUR, null, 2L, false),
                createEvent(3L, sessionId, TelemetryEventType.TAB_BLUR, null, 2L, false)
        );
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(score85Events);
        TelemetrySummaryResponse summary85 = proctorService.getSessionSummary(sessionId);
        assertEquals(85, summary85.integrityScore());
        assertEquals(IntegrityRiskLevel.CLEAN, summary85.riskLevel());

        // Boundary 84: 2 PASTE_DUMP (2 * 8 = 16 penalty -> 84)
        List<TelemetryEvent> score84Events = List.of(
                createEvent(1L, sessionId, TelemetryEventType.PASTE_DUMP, 100, null, false),
                createEvent(2L, sessionId, TelemetryEventType.PASTE_DUMP, 100, null, false)
        );
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(score84Events);
        TelemetrySummaryResponse summary84 = proctorService.getSessionSummary(sessionId);
        assertEquals(84, summary84.integrityScore());
        assertEquals(IntegrityRiskLevel.SUSPICIOUS, summary84.riskLevel());

        // Boundary 60: 8 TAB_BLUR (8 * 5 = 40 penalty -> 60)
        List<TelemetryEvent> score60Events = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            score60Events.add(createEvent((long) i, sessionId, TelemetryEventType.TAB_BLUR, null, 2L, false));
        }
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(score60Events);
        TelemetrySummaryResponse summary60 = proctorService.getSessionSummary(sessionId);
        assertEquals(60, summary60.integrityScore());
        assertEquals(IntegrityRiskLevel.SUSPICIOUS, summary60.riskLevel());

        // Boundary 59: 5 TAB_BLUR (25) + 2 PASTE_DUMP (16) = 41 penalty -> 59
        List<TelemetryEvent> score59Events = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            score59Events.add(createEvent((long) i, sessionId, TelemetryEventType.TAB_BLUR, null, 2L, false));
        }
        score59Events.add(createEvent(50L, sessionId, TelemetryEventType.PASTE_DUMP, 100, null, false));
        score59Events.add(createEvent(51L, sessionId, TelemetryEventType.PASTE_DUMP, 100, null, false));
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(score59Events);
        TelemetrySummaryResponse summary59 = proctorService.getSessionSummary(sessionId);
        assertEquals(59, summary59.integrityScore());
        assertEquals(IntegrityRiskLevel.CHEATING_FLAGGED, summary59.riskLevel());
    }

    @Test
    @DisplayName("D7.6: isEventSuspicious returns false for all 8 new lifecycle event types")
    void testLifecycleEventsNeverSuspicious() {
        Long sessionId = 6L;
        TelemetryEventType[] lifecycleTypes = {
                TelemetryEventType.VERIFY_CAMERA_OK,
                TelemetryEventType.VERIFY_MIC_OK,
                TelemetryEventType.VERIFY_SCREEN_OK,
                TelemetryEventType.VERIFY_SCREEN_REJECTED,
                TelemetryEventType.SHARE_LOST,
                TelemetryEventType.SHARE_RESTORED,
                TelemetryEventType.SECONDARY_CAMERA_CONNECTED,
                TelemetryEventType.SINGLE_CAMERA_ACKNOWLEDGED
        };

        ArgumentCaptor<TelemetryEvent> captor = ArgumentCaptor.forClass(TelemetryEvent.class);
        when(eventRepository.save(captor.capture())).thenAnswer(inv -> inv.getArgument(0));

        for (TelemetryEventType type : lifecycleTypes) {
            RecordTelemetryRequest req = new RecordTelemetryRequest(sessionId, type, 5000, 600L, "lifecycle event");
            TelemetrySummaryResponse.TelemetryEventResponse resp = proctorService.recordEvent(req);
            assertFalse(resp.isFlagged(), "Lifecycle event " + type + " should never be flagged as suspicious");
        }

        List<TelemetryEvent> savedEvents = captor.getAllValues();
        assertEquals(8, savedEvents.size());
        for (TelemetryEvent ev : savedEvents) {
            assertFalse(ev.isFlagged());
        }
    }

    @Test
    @DisplayName("V6-10 (G6-10-a): 90s silent window produces flagged NO_SPEECH_GAP event and bounded score deduction")
    void testV610_G610a_90sSilentWindow_EmitsFlaggedEventAndDeductsScore() {
        Long sessionId = 146L;
        ArgumentCaptor<TelemetryEvent> captor = ArgumentCaptor.forClass(TelemetryEvent.class);
        when(eventRepository.save(captor.capture())).thenAnswer(inv -> inv.getArgument(0));

        RecordTelemetryRequest req = new RecordTelemetryRequest(
                sessionId,
                TelemetryEventType.NO_SPEECH_GAP,
                null,
                90L,
                "Continuous silence of 90s observed"
        );
        TelemetrySummaryResponse.TelemetryEventResponse resp = proctorService.recordEvent(req);

        assertTrue(resp.isFlagged(), "90s silence gap (>= 60s threshold) must be flagged");
        assertEquals(90L, resp.durationSeconds());

        TelemetryEvent event = createEvent(1L, sessionId, TelemetryEventType.NO_SPEECH_GAP, null, 90L, true);
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(List.of(event));

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);
        // 100 - 5 = 95
        assertEquals(95, summary.integrityScore());
        assertEquals(IntegrityRiskLevel.CLEAN, summary.riskLevel());
        assertFalse(summary.anomalyFlags().isEmpty());
        assertTrue(summary.anomalyFlags().get(0).contains("90 seconds"));
    }

    @Test
    @DisplayName("V6-10 (G6-10-b Honest Judge): 30s silence gap is below threshold and must NOT be flagged")
    void testV610_G610b_30sGap_NotFlagged() {
        Long sessionId = 147L;
        when(eventRepository.save(any(TelemetryEvent.class))).thenAnswer(inv -> inv.getArgument(0));

        RecordTelemetryRequest req = new RecordTelemetryRequest(
                sessionId,
                TelemetryEventType.NO_SPEECH_GAP,
                null,
                30L,
                "Brief 30s silence"
        );
        TelemetrySummaryResponse.TelemetryEventResponse resp = proctorService.recordEvent(req);

        assertFalse(resp.isFlagged(), "30s gap (< 60s threshold) must NOT be flagged");
    }

    @Test
    @DisplayName("V6-10: Multiple NO_SPEECH_GAP events capped at 15 points deduction and never triggers NO_HIRE")
    void testV610_MultipleGaps_CappedAt15Deduction_NeverTriggersNoHire() {
        Long sessionId = 148L;
        List<TelemetryEvent> events = List.of(
                createEvent(1L, sessionId, TelemetryEventType.NO_SPEECH_GAP, null, 90L, true),
                createEvent(2L, sessionId, TelemetryEventType.NO_SPEECH_GAP, null, 80L, true),
                createEvent(3L, sessionId, TelemetryEventType.NO_SPEECH_GAP, null, 70L, true),
                createEvent(4L, sessionId, TelemetryEventType.NO_SPEECH_GAP, null, 100L, true)
        );
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(events);

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);
        // 4 gaps * 5 = 20, but capped at 15 -> score 85 (CLEAN)
        assertEquals(85, summary.integrityScore());
        assertEquals(IntegrityRiskLevel.CLEAN, summary.riskLevel());
        assertEquals(4, summary.anomalyFlags().size());
    }

    @Test
    @DisplayName("QB-59 FIX-12: COPY_ATTEMPT (-5), IDLE_TIMEOUT (-5), SHARE_LOST (-8), VERIFY_SCREEN_REJECTED (-10) apply penalties and anomaly flags")
    void testQb59_FourNewEventsPenalizedAndFlagged() {
        Long sessionId = 5901L;
        List<TelemetryEvent> events = List.of(
                createEvent(1L, sessionId, TelemetryEventType.COPY_ATTEMPT, 120, null, false),
                createEvent(2L, sessionId, TelemetryEventType.IDLE_TIMEOUT, null, 120L, false),
                createEvent(3L, sessionId, TelemetryEventType.SHARE_LOST, null, null, false),
                createEvent(4L, sessionId, TelemetryEventType.VERIFY_SCREEN_REJECTED, null, null, false)
        );
        when(eventRepository.findBySessionIdOrderByTimestampAsc(sessionId)).thenReturn(events);

        TelemetrySummaryResponse summary = proctorService.getSessionSummary(sessionId);

        // Total penalty = 5 + 5 + 8 + 10 = 28 -> 100 - 28 = 72
        assertEquals(72, summary.integrityScore());
        assertEquals(4, summary.anomalyFlags().size());
        assertTrue(summary.anomalyFlags().stream().anyMatch(f -> f.contains("copy attempt")));
        assertTrue(summary.anomalyFlags().stream().anyMatch(f -> f.contains("inactivity timeout")));
        assertTrue(summary.anomalyFlags().stream().anyMatch(f -> f.contains("Screen share interrupted")));
        assertTrue(summary.anomalyFlags().stream().anyMatch(f -> f.contains("rejected")));
    }

    @Test
    @DisplayName("QB-59 FIX-12: Single COPY_ATTEMPT penalty equals default 5 and neutral events add 0")
    void testQb59_IndividualPenaltyAndNeutralEvents() {
        Long s1 = 5902L;
        when(eventRepository.findBySessionIdOrderByTimestampAsc(s1)).thenReturn(List.of(
                createEvent(10L, s1, TelemetryEventType.COPY_ATTEMPT, 50, null, false),
                createEvent(11L, s1, TelemetryEventType.TAB_FOCUS, null, null, false)
        ));
        TelemetrySummaryResponse r1 = proctorService.getSessionSummary(s1);
        assertEquals(95, r1.integrityScore());
        assertEquals(1, r1.anomalyFlags().size());

        Long s2 = 5903L;
        when(eventRepository.findBySessionIdOrderByTimestampAsc(s2)).thenReturn(List.of(
                createEvent(12L, s2, TelemetryEventType.VERIFY_SCREEN_REJECTED, null, null, false)
        ));
        TelemetrySummaryResponse r2 = proctorService.getSessionSummary(s2);
        assertEquals(90, r2.integrityScore());
        assertEquals(1, r2.anomalyFlags().size());
    }
}
