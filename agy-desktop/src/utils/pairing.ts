export interface PairingPayload {
  name: string;
  baseUrl: string;
  token: string;
  rawUri: string;
}

export interface ParseResult<T> {
  ok: true;
  value: T;
}

export interface ParseError {
  ok: false;
  error: string;
}

/**
 * Pure parser for agy-bridge pairing URIs:
 * agybridge://v1/pair?name=ubuntu-dev-01&url=http%3A%2F%2F100.64.0.10%3A8787&token=<raw-token>
 */
export function parsePairingUri(rawUri: string): ParseResult<PairingPayload> | ParseError {
  const trimmed = rawUri.trim();
  if (!trimmed) {
    return { ok: false, error: 'Pairing URI cannot be empty.' };
  }

  let url: URL;
  try {
    url = new URL(trimmed);
  } catch (err) {
    return { ok: false, error: `Invalid pairing URI format: ${(err as Error).message}` };
  }

  if (url.protocol.toLowerCase() !== 'agybridge:') {
    return {
      ok: false,
      error: `Unsupported scheme "${url.protocol}" (expected agybridge://).`,
    };
  }

  if (url.hostname.toLowerCase() !== 'v1') {
    return {
      ok: false,
      error: `Unsupported pairing version "${url.hostname}" (expected v1).`,
    };
  }

  const normalizedPath = url.pathname.replace(/\/+$/, '');
  if (normalizedPath !== '/pair') {
    return {
      ok: false,
      error: `Invalid pairing path "${url.pathname}" (expected /pair).`,
    };
  }

  const rawTargetUrl = url.searchParams.get('url')?.trim() ?? '';
  const token = url.searchParams.get('token')?.trim() ?? '';
  if (!rawTargetUrl) {
    return { ok: false, error: 'Pairing URI is missing required "url" parameter.' };
  }
  if (!token) {
    return { ok: false, error: 'Pairing URI is missing required "token" parameter.' };
  }

  const norm = normalizeBaseUrl(rawTargetUrl);
  if (!norm.ok) {
    return norm;
  }

  let fallbackHost = norm.value;
  try {
    fallbackHost = new URL(norm.value).hostname || norm.value;
  } catch {
    // ignore
  }

  const name = url.searchParams.get('name')?.trim() || fallbackHost;
  return {
    ok: true,
    value: {
      name,
      baseUrl: norm.value,
      token,
      rawUri: trimmed,
    },
  };
}

export function normalizeBaseUrl(rawUrl: string): ParseResult<string> | ParseError {
  const trimmed = rawUrl.trim();
  if (!trimmed) {
    return { ok: false, error: 'Server URL cannot be empty.' };
  }

  const withScheme = trimmed.includes('://') ? trimmed : `http://${trimmed}`;
  let parsed: URL;
  try {
    parsed = new URL(withScheme);
  } catch (err) {
    return { ok: false, error: `Invalid server URL: ${(err as Error).message}` };
  }

  const proto = parsed.protocol.toLowerCase();
  if (proto !== 'http:' && proto !== 'https:') {
    return { ok: false, error: `Only http:// or https:// is supported (got ${proto}).` };
  }
  if (!parsed.hostname) {
    return { ok: false, error: 'Server URL must include a valid host or IP address.' };
  }
  if (parsed.username || parsed.password) {
    return { ok: false, error: 'Embedded username/password credentials in URL are not allowed.' };
  }
  if (parsed.port) {
    const portNum = Number(parsed.port);
    if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
      return { ok: false, error: `Invalid port number: ${parsed.port}` };
    }
  }

  const cleanPath = parsed.pathname.replace(/\/+$/, '');
  const portSuffix = parsed.port ? `:${parsed.port}` : '';
  return {
    ok: true,
    value: `${proto}//${parsed.hostname}${portSuffix}${cleanPath}`,
  };
}

export function isPrivateOrMeshHost(host: string): boolean {
  const h = host.trim().toLowerCase().replace(/^\[|\]$/g, '');
  if (!h) return false;
  if (h === 'localhost' || h === '::1' || h.endsWith('.ts.net') || h.endsWith('.local')) {
    return true;
  }
  if (h.startsWith('fd') || h.startsWith('fc') || h.startsWith('fe80:')) {
    return true;
  }
  const parts = h.split('.');
  if (parts.length !== 4) return false;
  const octets = parts.map((p) => Number(p));
  if (octets.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return false;
  const [a, b] = octets;
  if (a === 10 || a === 127) return true;
  if (a === 172 && b >= 16 && b <= 31) return true;
  if (a === 192 && b === 168) return true;
  if (a === 100 && b >= 64 && b <= 127) return true;
  return false;
}

/**
 * Strict agy ToS path guard (case-insensitive for Windows & POSIX):
 * Rejects any path referencing `.gemini` directory segments.
 */
export function isForbiddenGeminiPath(path: string): boolean {
  const normalized = path.replace(/\\/g, '/').toLowerCase();
  const segments = normalized.split('/').filter(Boolean);
  return segments.some((seg) => seg === '.gemini');
}
