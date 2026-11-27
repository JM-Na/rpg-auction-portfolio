import { relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import { clearFailureReport, writeFailureReport } from './failure-report.mjs';

const reportFile = 'frontend-playwright.json';
const root = fileURLToPath(new URL('../', import.meta.url));
const categories = ['hook', 'fixture', 'expect', 'test.step', 'pw:api', 'test.attach'];
const testStatuses = ['passed', 'failed', 'timedOut', 'interrupted', 'skipped'];
const runFailureStatuses = ['failed', 'timedout', 'interrupted'];

function sourceLocation(location) {
  if (!location) return null;
  const file = relative(root, location.file).replaceAll('\\', '/');
  if (!/^test\/ui\/[a-z0-9_./-]+\.spec\.mjs$/i.test(file) || file.split('/').includes('..')) return null;
  return { file, line: location.line, column: location.column };
}

function failedSteps(steps) {
  return steps.flatMap(step => {
    const nested = failedSteps(step.steps);
    if (!step.error) return nested;
    const category = categories.includes(step.category) ? step.category : 'other';
    return [{ category, location: sourceLocation(step.location), durationMs: step.duration }, ...nested];
  });
}

// 테스트 이름, 오류 원문, 첨부 파일 등 실행 중 데이터가 포함될 수 있는 필드는 기록하지 않는다.
export default class FailureReporter {
  failures = [];
  runnerErrors = 0;

  onBegin() {
    clearFailureReport(reportFile);
  }

  onError() {
    this.runnerErrors += 1;
  }

  onTestEnd(test, result) {
    if (result.status === test.expectedStatus || result.status === 'skipped') return;
    this.failures.push({
      location: sourceLocation(test.location),
      status: testStatuses.includes(result.status) ? result.status : 'unknown',
      expectedStatus: testStatuses.includes(test.expectedStatus) ? test.expectedStatus : 'unknown',
      retry: result.retry,
      durationMs: result.duration,
      steps: failedSteps(result.steps).slice(-12),
    });
  }

  onEnd(result) {
    if (result.status === 'passed') return;
    writeFailureReport(reportFile, {
      status: runFailureStatuses.includes(result.status) ? result.status : 'unknown',
      runnerErrors: this.runnerErrors,
      failures: this.failures,
    });
  }
}
