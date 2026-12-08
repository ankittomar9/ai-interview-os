# QB-59 Execution Report (Gemini)

## 1. Status

`COMPLETE` — Base commit `2f55873` (`origin/master`), implemented on branch `feat/qb59-bug-fix-pack` in a single atomic commit.

---

## 2. Fix table

| ID | Files touched | Marker present | Tests | Result |
|---|---|---|---|---|
| **FIX-01** | `evaluation-report-service/.../EvaluationReportService.java` | `// QB-59:` | `EvaluationReportQb59Test`, `EvaluationReportServiceTest` | `PASS` |
| **FIX-02** | `evaluation-report-service/.../EvaluationReportService.java` | `// QB-59:` | `EvaluationReportQb59Test` | `PASS` |
| **FIX-03** | `evaluation-report-service/.../SessionServiceClient.java`, `EvaluationReportService.java` | `// QB-59:` | `EvaluationReportQb59Test` | `PASS` |
| **FIX-04** | `evaluation-report-service/.../EvaluationReportService.java` | `// QB-59:` | `EvaluationReportQb59Test`, `EvaluationReportServiceTest` | `PASS` |
| **FIX-05** | `ai-orchestrator-service/.../RubricService.java` | `// QB-59:` | `Qb59AiChainAndRubricTest#testFix05_RubricCrossProviderGeminiFailover` | `PASS` |
| **FIX-06** | `ai-orchestrator-service/.../AiOrchestratorService.java`, `OpenAiCompatibleClient.java` | `// QB-59:` | `Qb59AiChainAndRubricTest#testFix06_*` | `PASS` |
| **FIX-07** | `ai-orchestrator-service/.../RubricService.java`, `OpenAiCompatibleClient.java` | `// QB-59:` | `Qb59AiChainAndRubricTest#testFix07_*`, `RubricServiceTest` | `PASS` |
| **FIX-08** | `ai-orchestrator-service/src/main/resources/application.yaml`, `GeminiClient.java` | `# QB-59:` / `// QB-59:` | `Qb59AiChainAndRubricTest#testFix08_*` | `PASS` |
| **FIX-09** | `ai-orchestrator-service/.../RestClientConfig.java` | `// QB-59:` | `Qb59AiChainAndRubricTest#testFix09_*` | `PASS` |
| **FIX-10** | `interview-session-service/.../VaultController.java` | `// QB-59:` | `Qb59VaultAndRunnerTest#testFix10_*` | `PASS` |
| **FIX-11** | `interview-session-service/.../LldMavenRunner.java`, `SqlPostgresRunner.java` | `// QB-59:` | `Qb59VaultAndRunnerTest#testFix11_*` | `PASS` |
| **FIX-12** | `proctor-sentinel-service/.../ProctorScoringProperties.java`, `ProctorSentinelService.java` | `// QB-59:` | `ProctorSentinelServiceTest#testQb59_*` | `PASS` |
| **FIX-13** | `ai-orchestrator-service/.../RubricSchema.java`, `RubricDimension.java` | `// QB-59:` | `Qb59AiChainAndRubricTest#testFix13_*` | `PASS` |
| **FIX-14** | `frontend/src/components/DiagnosticReportView.tsx` | `{/* QB-59: ... */}` / `// QB-59:` | `DiagnosticReportViewQb59.test.ts` | `PASS` |
| **FIX-15** | `frontend/src/components/DiagnosticReportView.tsx` | `{/* QB-59: ... */}` | `DiagnosticReportViewQb59.test.ts` | `PASS` |

---

## 3. Test receipts

### Added / updated test cases enumerated

1. **`evaluation-report-service`** (`EvaluationReportQb59Test.java`, 6 new tests; `EvaluationReportServiceTest.java`, 1 existing assertion updated for FIX-01):
   - `EvaluationReportQb59Test#testWorkedExampleCandidateA_UncappedAndStrongHireEligible` (FIX-01 / FIX-02)
   - `EvaluationReportQb59Test#testWorkedExampleCandidateB_IntegrityDecoupledFromOverallScore` (FIX-02)
   - `EvaluationReportQb59Test#testWorkedExampleCandidateC_ZeroEvidence` (FIX-01 / FIX-02)
   - `EvaluationReportQb59Test#testSubmissionsLedgerPrecedenceAndRecoveryBonus` (FIX-03 / FIX-01)
   - `EvaluationReportQb59Test#testNonCodingLlmWeightedOverall` (FIX-02 / FIX-13)
   - `EvaluationReportQb59Test#testFastVerifiedSolvePreservesVerdict` (FIX-04)
   - `EvaluationReportServiceTest#testExecutionScoreWithNoExecutions`: updated `codeQuality` expectation from `<= 40` to `50` per FIX-01 (`min(100, 50 + round(0.3 * 0)) = 50`).
2. **`ai-orchestrator-service`** (`Qb59AiChainAndRubricTest.java`, 7 new tests; `RubricServiceTest.java`, 1 existing test updated for FIX-07):
   - `Qb59AiChainAndRubricTest#testFix05_RubricCrossProviderGeminiFailover` (FIX-05)
   - `Qb59AiChainAndRubricTest#testFix06_GroqAllowedModelsRejectsForeignModelName` (FIX-06)
   - `Qb59AiChainAndRubricTest#testFix06_FailoverPassesTaskKeywordNotPrimaryModel` (FIX-06)
   - `Qb59AiChainAndRubricTest#testFix07_UnauthorizedShortCircuitsAfterSingleAttempt` (FIX-07)
   - `Qb59AiChainAndRubricTest#testFix08_YamlDefaultAndThinkingConfigConditional` (FIX-08)
   - `Qb59AiChainAndRubricTest#testFix09_RestClientTimeoutDefaultAndOverride` (FIX-09)
   - `Qb59AiChainAndRubricTest#testFix13_AgenticAndIncidentSchemasAndWeightSums` (FIX-13)
   - `RubricServiceTest#testEvaluateRubric_GroqPrimary_PermissiveMode_RecordsEgressAndDispatches`: updated expectation after pre-dispatch `GROQ_RUBRIC_PRIMARY` removal per FIX-07 (`verify(egressTracker, never()).recordCloudCall("GROQ_RUBRIC_PRIMARY")`).
3. **`interview-session-service`** (`Qb59VaultAndRunnerTest.java`, 2 new tests):
   - `Qb59VaultAndRunnerTest#testFix10_RelativeAndAbsoluteVaultManifestResolution` (FIX-10)
   - `Qb59VaultAndRunnerTest#testFix11_SingleRetryOnNoHttpResponseInBothRunners` (FIX-11)
4. **`proctor-sentinel-service`** (`ProctorSentinelServiceTest.java`, 2 new tests + `D7.1` narrowed to 6 neutral/positive lifecycle events):
   - `ProctorSentinelServiceTest#testLifecycleTypesProduceCleanScore` (removed `SHARE_LOST` & `VERIFY_SCREEN_REJECTED` now scored per FIX-12)
   - `ProctorSentinelServiceTest#testQb59_FourNewEventsPenalizedAndFlagged` (FIX-12)
   - `ProctorSentinelServiceTest#testQb59_IndividualPenaltyAndNeutralEvents` (FIX-12)
5. **`frontend`** (`DiagnosticReportViewQb59.test.ts`, 2 new tests):
   - `QB-59 FIX-14: DiagnosticReportView renders server-side report.scorecard?.integrityScore everywhere without client calculateIntegrityScore`
   - `QB-59 FIX-15: DiagnosticReportView does not mount Dr. Anya Chen orb or FloatingAiOrb on report screen`

### Verbatim Maven Surefire receipts

**`mvn -f "D:\ai-interview-os\pom.xml" -pl evaluation-report-service -o -B test`**
```text
[INFO] Results:
[INFO]
[WARNING] Tests run: 35, Failures: 0, Errors: 0, Skipped: 1
[INFO]
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  16.342 s
[INFO] Finished at: 2026-12-08T23:42:17+05:30
[INFO] ------------------------------------------------------------------------
```

**`mvn -f "D:\ai-interview-os\pom.xml" -pl ai-orchestrator-service -o -B test`**
```text
[INFO] Results:
[INFO]
[WARNING] Tests run: 136, Failures: 0, Errors: 0, Skipped: 1
[INFO]
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  17.172 s
[INFO] Finished at: 2026-12-08T23:43:18+05:30
[INFO] ------------------------------------------------------------------------
```

**`mvn -f "D:\ai-interview-os\pom.xml" -pl interview-session-service -o -B test`**
```text
[INFO] Results:
[INFO]
[WARNING] Tests run: 317, Failures: 0, Errors: 0, Skipped: 1
[INFO]
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  31.392 s
[INFO] Finished at: 2026-12-08T23:45:08+05:30
[INFO] ------------------------------------------------------------------------
```

**`mvn -f "D:\ai-interview-os\pom.xml" -pl proctor-sentinel-service -o -B test`**
```text
[INFO] Results:
[INFO]
[WARNING] Tests run: 15, Failures: 0, Errors: 0, Skipped: 1
[INFO]
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  9.921 s
[INFO] Finished at: 2026-12-08T23:45:51+05:30
[INFO] ------------------------------------------------------------------------
```

*(All skipped counts above are pre-existing `@Disabled` context-load tests present at baseline `2f55873`.)*

### Verbatim `scripts/count-tests.sh --markdown` receipt

```markdown
| Module | Test Files (on disk) | Test Cases | Assertions | Skipped | Status |
|---|---|---|---|---|---|
| `ai-orchestrator-service` | 20 | 136 | 505 | 1 | PASS |
| `interview-session-service` | 45 | 225 | 848 | 1 | PASS |
| `frontend` | 54 | 330 | 1291 | 0 | PASS |
| **Total / Reactor** | **119** | **691** | **2644** | **2** | **PASS** |
```

### Verbatim FE `npm test` & `npm run build` receipts

**`npm --prefix "D:\ai-interview-os\frontend" test`**
```text
1..202
# tests 330
# suites 42
# pass 330
# fail 0
# cancelled 0
# skipped 0
# todo 0
# duration_ms 6306.0698
```

**`npm --prefix "D:\ai-interview-os\frontend" run build`**
```text
✓ built in 1.12s
```

---

## 4. Scoring receipts

- **(a) Clean first-try coding (`exec=100, turns=9, no recovery, integrity=100`)**:
  - `technicalScore = 100`, `problemSolvingScore = min(100, 30 + 50 + 0) = 80`, `codeQualityScore = min(100, 50 + round(0.3*100)) = 80`, `communicationScore = min(100, 30 + 5*9) = 75`, `requirementsClarityScore = min(100, 40 + 5*9) = 85`.
  - CODING weighted overall (`0.30*tech + 0.20*cq + 0.20*rc + 0.15*comm + 0.15*ps`): `0.30*100 + 0.20*80 + 0.20*85 + 0.15*75 + 0.15*80 = 30 + 16 + 17 + 11.25 + 12 = 86.25 -> 86` -> `STRONG_HIRE` (`86 >= 85` and `integrityScore 100 >= 80`). Verified in `EvaluationReportQb59Test#testWorkedExampleCandidateA_UncappedAndStrongHireEligible`.
  - *Note on SPEC §O worked-example prose*: Spec FIX-01 specifies `requirementsClarityScore = min(100, 40 + 5 * candidateTurns)` which yields `85` at `turns = 9` (and `overall = 86`); SPEC §O prose wrote `rc 75` and `= 89` whereas `0.30*100 + 0.20*80 + 0.20*75 + 0.15*75 + 0.15*80 = 84.25`. Implementation follows the exact normative FIX-01/FIX-02 formulas faithfully.
- **(b) Integrity decoupled (`exec=100, turns=9, integrity 40 vs 100`)**:
  - Varying `integrityScore` between `40` and `100` produces identical `overallScore = 86`; `integrityScore = 40` triggers the verdict gate (`STRONG_HIRE` / `HIRE` blocked -> `LEAN_HIRE`), while `overallScore` is unaffected. Verified in `EvaluationReportQb59Test#testWorkedExampleCandidateB_IntegrityDecoupledFromOverallScore`.
- **(c) Fast verified solve (`durationSeconds=90, dialogueTurns=2, verifiedPasses=1`) + zero-evidence (`exec=0, turns=2`)**:
  - Fast verified solve (`exec=100, turns=2`): `tech=100, ps=80, cq=80, comm=40, rc=50` -> `overall = 74`, keeps computed verdict `HIRE` (`74 >= 70`, `verifiedPasses >= 1`, `integrity >= 70`) with short-session disclosure appended. Verified in `EvaluationReportQb59Test#testFastVerifiedSolvePreservesVerdict`.
  - Zero-evidence (`exec=0, turns=2`): `tech=0, ps=30, cq=50, comm=40, rc=50` -> `overall = 30.5 -> 30`, `NO_HIRE`. Verified in `EvaluationReportQb59Test#testWorkedExampleCandidateC_ZeroEvidence`.

---

## 5. Deviations

Deviations: NONE

---

## 6. Self-audit

Executed `qb59_verify.sh` from repo root (`D:\ai-interview-os`) via WSL bash prior to removing the transient script and committing:

```text
PASS: FIX-01a: tech cap removed
PASS: FIX-01b: ps cap removed
PASS: FIX-01c: ERS marker
PASS: FIX-02a: old overall formula gone
PASS: FIX-02b: weighted math present
PASS: FIX-03a: ledger reference in ERS
PASS: FIX-03b: ledger via SessionServiceClient
PASS: FIX-04: premature guard rewritten
PASS: FIX-04b: evidence-based guard present
PASS: FIX-05: GEMINI failover present in RubricService
PASS: FIX-07a: pre-dispatch egress record removed
PASS: FIX-06a: allowedModels validation in OACC
PASS: FIX-06b: OACC marker
PASS: FIX-06c: AOS failover marker
PASS: FIX-07b: 401/403 short-circuit in OACC
PASS: FIX-08a: flash-lite default
PASS: FIX-08b: thinking budget config
PASS: FIX-09: read timeout 90s/env
PASS: FIX-10: manifest under vault root
PASS: FIX-11a: LLD stale-socket retry present
PASS: FIX-11b: SQL runner stale-socket retry present
PASS: FIX-12: COPY_ATTEMPT branch
PASS: FIX-12: IDLE_TIMEOUT branch
PASS: FIX-12: SHARE_LOST branch
PASS: FIX-12: VERIFY_SCREEN_REJECTED branch
PASS: FIX-12b: penalty props
PASS: FIX-13a: AGENTIC schema
PASS: FIX-13b: INCIDENT schema
PASS: FIX-13c: agentic dims
PASS: FIX-13d: incident dims
PASS: FIX-14a: DRV marker
PASS: FIX-14b: reducer usage removed
PASS: FIX-15: orb mount changed
PASS: G0: scope within whitelist
PASS: G0b: report file exists
PASS: G1: marker census (22 files)
QB-59 GATES: ALL GREEN
```

Working tree scope verified via `git -C "D:\ai-interview-os" status -s`: only the §K whitelisted source files, unit test files, and `collab/gemini/QB-59-REPORT.md` are included; transient `qb59_verify.sh` removed before commit.

---

## 7. Annex

1. **FIX-03 Ledger transport choice**: Reused the existing read-only endpoint `GET /api/v1/sessions/{id}/submissions` in `InterviewSessionController.java` (already returning `List<InterviewSessionDocument.SubmissionEntry>`), adding `getSessionSubmissions(Long id)` and `SubmissionEntryDto` to `evaluation-report-service`'s `SessionServiceClient.java`. No changes to `interview-session-service` controllers/DTOs were needed. Regex parsing over `CODE_EXECUTION` prose is retained strictly as legacy back-compat fallback ONLY when `submissionsLedger` is empty; when non-empty, `CODE_EXECUTION` prose is ignored.
2. **FIX-08 Google Gemini `thinkingConfig` API reference**: Verified against Google AI Gemini API docs (`https://ai.google.dev/gemini-api/docs/thinking`) — REST JSON nests `"thinkingConfig": { "thinkingBudget": <int> }` inside `"generationConfig"`. `GeminiClient` emits this field only when `ai.providers.gemini.thinking-budget` (`GEMINI_THINKING_BUDGET`) is non-blank and parses as an integer; blank preserves exact pre-fix behavior.
3. **FIX-10 Same-family check (`VaultArchiveService`)**: Audited all path writes in `VaultArchiveService.java` (e.g. `stageVault`: `L173`/`L264`) and confirmed manifests/artifacts already resolve under `vaultProperties.getRoot()` via `VaultPathPolicy.resolveSessionPath(...)` without CWD resolution. Only `VaultController.getSessionVault` needed the relative-under-root fix.
4. **FIX-11 Same-family discovery (`SqlPostgresRunner`)**: Wrapped docker-java HTTP operations (`createContainerCmd`, `startContainerCmd`, `copyArchiveToContainerCmd`, `inspectContainerCmd`, `inspectImageCmd`) in `executeWithNoHttpRetry` (max 1 retry when cause chain contains `NoHttpResponse`) across both `LldMavenRunner` and `SqlPostgresRunner`. `SqlPostgresRunner#establishConnectionWithRetry` (JDBC retry) was left untouched.
5. **FIX-13 Weights & applicability (`AGENTIC_ENGINEERING` / `SYSTEM_TROUBLESHOOTING`)**: Implemented Z-specified weights (`0.25/0.20/0.20/0.20/0.15` for both tracks) in `RubricDimension.java` and mirrored them in `EvaluationReportService#NON_CODING_DIM_WEIGHTS` without editing `docs/evaluation-model.md`. Changed `"RIGOR"` match in `EvaluationReportService#isDimensionApplicable` to exact equality (`"RIGOR".equals(upper)`) so `AGENTIC_ENGINEERING`'s `EVALUATION_RIGOR` is not misfiltered as a `SYSTEM_DESIGN` dimension.
6. **Test expectation updates**: Updated `EvaluationReportServiceTest#testExecutionScoreWithNoExecutions` (`codeQuality` 50 per FIX-01), `RubricServiceTest#testEvaluateRubric_GroqPrimary_PermissiveMode_RecordsEgressAndDispatches` (no pre-dispatch `GROQ_RUBRIC_PRIMARY` per FIX-07), and `ProctorSentinelServiceTest#testLifecycleTypesProduceCleanScore` (`SHARE_LOST` & `VERIFY_SCREEN_REJECTED` moved to scored tests per FIX-12).

---

## 8. Governance corrections

`collab/qwen/SPEC-019-POSTMERGE-REVIEW.md:20` labels SPEC-019 "production-ready" while all 3 MCP servers remain `[SIMULATED]` stubs (24 tags across the spec report) and `mcp.host.enabled` defaults to `false` (`ai-orchestrator-service/src/main/resources/application.yaml:58`). Recorded here as a governance correction per SPEC-Bug-FIX-2026-12-09 §G without altering the historical review file.
