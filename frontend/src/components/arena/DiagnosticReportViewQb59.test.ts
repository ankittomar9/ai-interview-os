import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

const reportSrc = fs.readFileSync(
  path.resolve(process.cwd(), 'src/components/DiagnosticReportView.tsx'),
  'utf-8'
);

test('QB-59 FIX-14: DiagnosticReportView renders server-side report.scorecard?.integrityScore everywhere without client calculateIntegrityScore', () => {
  assert.equal(
    reportSrc.includes('calculateIntegrityScore'),
    false,
    'Local calculateIntegrityScore function and invocation must be removed so integrity uses server truth'
  );
  assert.equal(
    reportSrc.includes('report.scorecard?.integrityScore ?? 100'),
    true,
    'Both top card and bottom integrity panel must use report.scorecard?.integrityScore'
  );
});

test('QB-59 FIX-15: DiagnosticReportView does not mount Dr. Anya Chen orb or FloatingAiOrb on report screen', () => {
  assert.equal(
    reportSrc.includes('personaName="Dr. Anya Chen"'),
    false,
    'Report screen must not mount Dr. Anya Chen coach assistant panel'
  );
  assert.equal(
    reportSrc.includes('<FloatingAiOrb'),
    false,
    'Report screen must not render FloatingAiOrb'
  );
});
