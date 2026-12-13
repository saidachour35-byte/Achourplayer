
type DiagnosticEntry = {
  time: string;
  section: 'STALKER' | 'VOD' | 'APP_EXPIRY';
  step: string;
  status: 'OK' | 'FAIL' | 'INFO';
  durationMs?: number;
  details?: Record<string, unknown>;
};

const STORAGE_KEY = 'achour_diagnostics_v1';
const MAX_ENTRIES = 300;

function safeDetails(value?: Record<string, unknown>) {
  if (!value) return {};

  const blocked = /token|mac|password|authorization|cookie|secret|portal|url|username/i;
  return Object.fromEntries(
    Object.entries(value).filter(([key]) => !blocked.test(key))
  );
}

export function diagnosticLog(
  section: DiagnosticEntry['section'],
  step: string,
  status: DiagnosticEntry['status'],
  details?: Record<string, unknown>,
  durationMs?: number
) {
  try {
    const entry: DiagnosticEntry = {
      time: new Date().toISOString(),
      section,
      step,
      status,
      durationMs,
      details: safeDetails(details)
    };

    const previous = JSON.parse(
      localStorage.getItem(STORAGE_KEY) || '[]'
    );

    const entries = Array.isArray(previous) ? previous : [];
    entries.push(entry);

    localStorage.setItem(
      STORAGE_KEY,
      JSON.stringify(entries.slice(-MAX_ENTRIES))
    );

    console.info('[ACHOUR DIAGNOSTICS]', entry);
  } catch (error) {
    console.warn('[ACHOUR DIAGNOSTICS] Could not save log');
  }
}

export function diagnosticStart() {
  return Date.now();
}

export function diagnosticElapsed(start: number) {
  return Math.max(0, Date.now() - start);
}

export function getDiagnosticReport(): string {
  try {
    return localStorage.getItem(STORAGE_KEY) || '[]';
  } catch {
    return '[]';
  }
}

export function clearDiagnosticReport() {
  try {
    localStorage.removeItem(STORAGE_KEY);
  } catch {
    // Ignore storage errors.
  }
}
