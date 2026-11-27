import { mkdirSync, rmSync, writeFileSync } from 'node:fs';

const reportDirectory = new URL('../test-diagnostics/', import.meta.url);

export function clearFailureReport(name) {
  rmSync(new URL(name, reportDirectory), { force: true });
}

export function writeFailureReport(name, report) {
  mkdirSync(reportDirectory, { recursive: true });
  writeFileSync(new URL(name, reportDirectory), JSON.stringify(report, null, 2) + '\n', { encoding: 'utf8' });
}
