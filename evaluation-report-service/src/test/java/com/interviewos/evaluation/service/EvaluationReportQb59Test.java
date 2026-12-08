package com.interviewos.evaluation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.interviewos.evaluation.client.AiRubricClient;
import com.interviewos.evaluation.client.ProctorServiceClient;
import com.interviewos.evaluation.client.SessionServiceClient;
import com.interviewos.evaluation.dto.DiagnosticReportResponse;
import com.interviewos.evaluation.entity.EvaluationReport;
import com.interviewos.evaluation.model.HiringVerdict;
import com.interviewos.evaluation.repository.EvaluationReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * QB-59 unit tests for FIX-01, FIX-02, FIX-03, and FIX-04.
 */
@ExtendWith(MockitoExtension.class)
class EvaluationReportQb59Test {

    @Mock
    private EvaluationReportRepository reportRepository;

    @Mock
    private SessionServiceClient sessionClient;

    @Mock
    private ProctorServiceClient proctorClient;

    @Mock
    private AiRubricClient aiRubricClient;

    @Mock
    private HumanTranscriptPdfGenerator pdfGenerator;

    @Mock
    private ProgressLedgerService progressLedgerService;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private EvaluationReportService evaluationReportService;

    @BeforeEach
    void setUp() {
        lenient().when(reportRepository.findBySessionId(any())).thenReturn(Optional.empty());
        lenient().when(reportRepository.save(any(EvaluationReport.class))).thenAnswer(inv -> {
            EvaluationReport r = inv.getArgument(0);
            r.setId(500L);
            return r;
        });
        lenient().when(aiRubricClient.evaluateRubric(any())).thenReturn(Optional.empty());
    }

    private List<SessionServiceClient.TranscriptMessageDto> candidateDialogueTurns(int count) {
        Instant t0 = Instant.parse("2026-12-08T10:00:00Z");
        List<SessionServiceClient.TranscriptMessageDto> list = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            list.add(new SessionServiceClient.TranscriptMessageDto(
                    (long) i, "CANDIDATE", "EXPLANATION",
                    "Candidate response turn " + i, null, t0.plusSeconds(i * 30L)
            ));
        }
        return list;
    }

    @Test
    @DisplayName("FIX-01/FIX-02 Worked Example A: exec=100, turns=9, no recovery, integrity=100 -> uncapped scores + STRONG_HIRE")
    void testWorkedExampleCandidateA_UncappedAndStrongHireEligible() {
        long sid = 5901L;
        when(sessionClient.getSessionById(sid)).thenReturn(new SessionServiceClient.SessionDetailsDto(
                sid, "cand-a", "Senior Java Engineer", "ALGORITHMS_DATA_STRUCTURES", "SENIOR",
                "Acme", "COMPLETED", 600L
        ));
        when(sessionClient.getSessionTranscript(sid)).thenReturn(candidateDialogueTurns(9));
        when(sessionClient.getSessionSubmissions(sid)).thenReturn(List.of(
                new SessionServiceClient.SubmissionEntryDto(
                        "sub-1", "two-sum", "SUBMIT", "PASSED", 4, 4, 22.0, 12.0,
                        "class Solution {}", LocalDateTime.now()
                )
        ));
        when(proctorClient.getSessionSummary(sid)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sid, 100, "LOW", "CLEAN", 5L, 0, 0, List.of())
        );

        DiagnosticReportResponse report = evaluationReportService.generateReport(sid);

        // Formula receipts: tech=100, ps=30+50=80, cq=50+30=80, comm=30+45=75, rc=40+45=85
        assertThat(report.scorecard().technicalAccuracy()).isEqualTo(100);
        assertThat(report.scorecard().problemSolving()).isEqualTo(80);
        assertThat(report.scorecard().codeQuality()).isEqualTo(80);
        assertThat(report.scorecard().communicationClarity()).isEqualTo(75);
        assertThat(report.scorecard().requirementsClarification()).isEqualTo(85);
        // 0.30*100 + 0.20*80 + 0.20*85 + 0.15*75 + 0.15*80 = 86.25 -> 86 (>= 85 STRONG_HIRE)
        assertThat(report.overallScore()).isEqualTo(86);
        assertThat(report.verdict()).isEqualTo(HiringVerdict.STRONG_HIRE);
    }

    @Test
    @DisplayName("FIX-02 Worked Example B: varying integrityScore 40 vs 100 leaves overallScore unchanged; only verdict gate reacts")
    void testWorkedExampleCandidateB_IntegrityDecoupledFromOverallScore() {
        long sidHigh = 5902L;
        long sidLow = 5903L;
        for (long sid : List.of(sidHigh, sidLow)) {
            when(sessionClient.getSessionById(sid)).thenReturn(new SessionServiceClient.SessionDetailsDto(
                    sid, "cand-b", "Java Dev", "ALGORITHMS_DATA_STRUCTURES", "MID",
                    "Acme", "COMPLETED", 600L
            ));
            when(sessionClient.getSessionTranscript(sid)).thenReturn(candidateDialogueTurns(9));
            when(sessionClient.getSessionSubmissions(sid)).thenReturn(List.of(
                    new SessionServiceClient.SubmissionEntryDto(
                            "sub-ok", "two-sum", "SUBMIT", "PASSED", 5, 5, 18.0, 10.0,
                            "class Solution {}", LocalDateTime.now()
                    )
            ));
        }
        when(proctorClient.getSessionSummary(sidHigh)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sidHigh, 100, "LOW", "CLEAN", 2L, 0, 0, List.of())
        );
        when(proctorClient.getSessionSummary(sidLow)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sidLow, 40, "HIGH", "FLAGGED", 5L, 3, 2, List.of("TAB_BLUR"))
        );

        DiagnosticReportResponse high = evaluationReportService.generateReport(sidHigh);
        DiagnosticReportResponse low = evaluationReportService.generateReport(sidLow);

        assertThat(low.overallScore()).isEqualTo(high.overallScore());
        assertThat(high.verdict()).isEqualTo(HiringVerdict.STRONG_HIRE);
        assertThat(low.verdict()).isNotEqualTo(HiringVerdict.STRONG_HIRE);
        assertThat(low.verdict()).isNotEqualTo(HiringVerdict.HIRE);
    }

    @Test
    @DisplayName("FIX-01/FIX-02 Worked Example C: exec=0, turns=2, no runs -> overall 30 and NO_HIRE")
    void testWorkedExampleCandidateC_ZeroEvidence() {
        long sid = 5904L;
        when(sessionClient.getSessionById(sid)).thenReturn(new SessionServiceClient.SessionDetailsDto(
                sid, "cand-c", "Java Dev", "ALGORITHMS_DATA_STRUCTURES", "JUNIOR",
                "Acme", "COMPLETED", 600L
        ));
        when(sessionClient.getSessionTranscript(sid)).thenReturn(candidateDialogueTurns(2));
        when(sessionClient.getSessionSubmissions(sid)).thenReturn(List.of());
        when(proctorClient.getSessionSummary(sid)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sid, 100, "LOW", "CLEAN", 1L, 0, 0, List.of())
        );

        DiagnosticReportResponse report = evaluationReportService.generateReport(sid);

        // tech=0, ps=30, cq=50, comm=40, rc=50 -> 0 + 10 + 10 + 6 + 4.5 = 30.5 -> 30
        assertThat(report.scorecard().technicalAccuracy()).isEqualTo(0);
        assertThat(report.scorecard().problemSolving()).isEqualTo(30);
        assertThat(report.scorecard().codeQuality()).isEqualTo(50);
        assertThat(report.scorecard().communicationClarity()).isEqualTo(40);
        assertThat(report.scorecard().requirementsClarification()).isEqualTo(50);
        assertThat(report.overallScore()).isEqualTo(30);
        assertThat(report.verdict()).isEqualTo(HiringVerdict.NO_HIRE);
    }

    @Test
    @DisplayName("FIX-03 & FIX-01: Non-empty submissionsLedger overrides contradictory CODE_EXECUTION prose and detects recovery")
    void testSubmissionsLedgerPrecedenceAndRecoveryBonus() {
        long sid = 5905L;
        when(sessionClient.getSessionById(sid)).thenReturn(new SessionServiceClient.SessionDetailsDto(
                sid, "cand-rec", "SWE", "ALGORITHMS_DATA_STRUCTURES", "MID",
                "Acme", "COMPLETED", 600L
        ));
        Instant t0 = Instant.parse("2026-12-08T10:00:00Z");
        when(sessionClient.getSessionTranscript(sid)).thenReturn(List.of(
                new SessionServiceClient.TranscriptMessageDto(1L, "CANDIDATE", "EXPLANATION", "First draft failed compile", null, t0),
                new SessionServiceClient.TranscriptMessageDto(2L, "CANDIDATE", "CODE_EXECUTION",
                        "Candidate executed code: 0/4 tests passed (COMPILE_ERROR) in 0.0ms. [problem:valid-parentheses]",
                        "broken", t0.plusSeconds(60)),
                new SessionServiceClient.TranscriptMessageDto(3L, "CANDIDATE", "EXPLANATION", "Fixed syntax and passed", null, t0.plusSeconds(300))
        ));
        when(sessionClient.getSessionSubmissions(sid)).thenReturn(List.of(
                new SessionServiceClient.SubmissionEntryDto(
                        "s1", "valid-parentheses", "RUN", "COMPILE_ERROR", 0, 4, 0.0, 0.0, "broken", LocalDateTime.now().minusMinutes(4)
                ),
                new SessionServiceClient.SubmissionEntryDto(
                        "s2", "valid-parentheses", "SUBMIT", "PASSED", 4, 4, 14.0, 11.0, "fixed", LocalDateTime.now()
                )
        ));
        when(proctorClient.getSessionSummary(sid)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sid, 95, "LOW", "CLEAN", 2L, 0, 0, List.of())
        );

        DiagnosticReportResponse report = evaluationReportService.generateReport(sid);

        // Ledger shows recovery (s1 compile error -> s2 PASSED), so exec=100 and ps = min(100, 30+50+10) = 90
        assertThat(report.scorecard().technicalAccuracy()).isEqualTo(100);
        assertThat(report.scorecard().problemSolving()).isEqualTo(90);
    }

    @Test
    @DisplayName("FIX-02 Non-CODING LLM track uses RubricDimension weights cleanly")
    void testNonCodingLlmWeightedOverall() {
        long sid = 5906L;
        when(sessionClient.getSessionById(sid)).thenReturn(new SessionServiceClient.SessionDetailsDto(
                sid, "cand-ag", "Agent Engineer", "AGENTIC_ENGINEERING", "SENIOR",
                "Acme", "COMPLETED", 900L
        ));
        when(sessionClient.getSessionTranscript(sid)).thenReturn(candidateDialogueTurns(5));
        when(sessionClient.getSessionSubmissions(sid)).thenReturn(List.of());
        when(proctorClient.getSessionSummary(sid)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sid, 100, "LOW", "CLEAN", 1L, 0, 0, List.of())
        );
        when(aiRubricClient.evaluateRubric(any())).thenReturn(Optional.of(new AiRubricClient.RubricResponseDto(
                List.of(
                        new AiRubricClient.DimensionScoreDto("TOOL_ORCHESTRATION", 100, "great", "mcp"),
                        new AiRubricClient.DimensionScoreDto("PROMPT_ENGINEERING", 80, "good", "sys"),
                        new AiRubricClient.DimensionScoreDto("CONTEXT_MANAGEMENT", 80, "good", "ctx"),
                        new AiRubricClient.DimensionScoreDto("EVALUATION_RIGOR", 60, "ok", "eval"),
                        new AiRubricClient.DimensionScoreDto("SAFETY_GUARDRAILS", 80, "good", "guard")
                ),
                List.of("Strong tool contracts"), List.of(), List.of("Day 1"), "Solid agent architecture.", true
        )));

        DiagnosticReportResponse report = evaluationReportService.generateReport(sid);

        // 0.25*100 + 0.20*80 + 0.20*80 + 0.20*60 + 0.15*80 = 25 + 16 + 16 + 12 + 12 = 81
        assertThat(report.overallScore()).isEqualTo(81);
    }

    @Test
    @DisplayName("FIX-04: Fast verified solve (<180s, <3 dialogue turns, verifiedPasses >= 1) keeps computed HIRE verdict")
    void testFastVerifiedSolvePreservesVerdict() {
        long sid = 5907L;
        when(sessionClient.getSessionById(sid)).thenReturn(new SessionServiceClient.SessionDetailsDto(
                sid, "cand-fast", "SWE", "ALGORITHMS_DATA_STRUCTURES", "MID",
                "Acme", "COMPLETED", 90L
        ));
        when(sessionClient.getSessionTranscript(sid)).thenReturn(List.of(
                new SessionServiceClient.TranscriptMessageDto(1L, "CANDIDATE", "EXPLANATION", "Hash map O(N)", null, Instant.parse("2026-12-08T10:00:00Z")),
                new SessionServiceClient.TranscriptMessageDto(2L, "CANDIDATE", "EXPLANATION", "Submitting now", null, Instant.parse("2026-12-08T10:01:20Z"))
        ));
        when(sessionClient.getSessionSubmissions(sid)).thenReturn(List.of(
                new SessionServiceClient.SubmissionEntryDto(
                        "s-fast", "two-sum", "SUBMIT", "PASSED", 4, 4, 8.0, 9.0, "class Solution {}", LocalDateTime.now()
                )
        ));
        when(proctorClient.getSessionSummary(sid)).thenReturn(
                new ProctorServiceClient.ProctorSummaryDto(sid, 100, "LOW", "CLEAN", 1L, 0, 0, List.of())
        );
        // Candidate has verifiedPasses=1, exec=100, turns=2 -> tech=100, ps=80, cq=80, comm=40, rc=50
        // overall = 0.30*100 + 0.20*80 + 0.20*50 + 0.15*40 + 0.15*80 = 30 + 16 + 10 + 6 + 12 = 74 >= 70 -> HIRE!
        DiagnosticReportResponse report = evaluationReportService.generateReport(sid);

        assertThat(report.overallScore()).isEqualTo(74);
        assertThat(report.verdict()).isEqualTo(HiringVerdict.HIRE);
        assertThat(report.executiveSummary()).contains("Short-session disclosure");
    }
}
