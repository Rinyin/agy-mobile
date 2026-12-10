/**
 * CSP-clean opt-in subtle Web Audio API cues (no media URLs or bundled audio files).
 */

export const SOUND_CUE_STORAGE_KEY = 'tern:sound-cue:v1';

export type SoundCueKind = 'completed' | 'failed' | 'approval';

export interface PlayCueOptions {
  enabled?: boolean;
  muted?: boolean;
}

interface CueNote {
  freq: number;
  offsetSec: number;
  durationSec: number;
  gain: number;
  type: OscillatorType;
}

const CUE_PATTERNS: Record<SoundCueKind, readonly CueNote[]> = {
  completed: [
    { freq: 523.25, offsetSec: 0, durationSec: 0.095, gain: 0.04, type: 'sine' },
    { freq: 659.25, offsetSec: 0.075, durationSec: 0.14, gain: 0.04, type: 'sine' },
  ],
  failed: [
    { freq: 329.63, offsetSec: 0, durationSec: 0.11, gain: 0.045, type: 'triangle' },
    { freq: 246.94, offsetSec: 0.095, durationSec: 0.16, gain: 0.045, type: 'triangle' },
  ],
  approval: [
    { freq: 587.33, offsetSec: 0, durationSec: 0.085, gain: 0.05, type: 'sine' },
    { freq: 783.99, offsetSec: 0.08, durationSec: 0.13, gain: 0.05, type: 'sine' },
  ],
};

type AudioContextCtor = new () => AudioContext;

let cachedAudioCtx: AudioContext | null = null;
let cachedAudioCtor: AudioContextCtor | null = null;

function getAudioContextCtor(): AudioContextCtor | null {
  if (typeof window === 'undefined') return null;
  const win = window as unknown as {
    AudioContext?: AudioContextCtor;
    webkitAudioContext?: AudioContextCtor;
  };
  return win.AudioContext ?? win.webkitAudioContext ?? null;
}

function getSharedAudioContext(): AudioContext | null {
  const Ctor = getAudioContextCtor();
  if (!Ctor) return null;
  if (cachedAudioCtx && cachedAudioCtor === Ctor && cachedAudioCtx.state !== 'closed') {
    return cachedAudioCtx;
  }
  try {
    cachedAudioCtx = new Ctor();
    cachedAudioCtor = Ctor;
    return cachedAudioCtx;
  } catch {
    cachedAudioCtx = null;
    cachedAudioCtor = null;
    return null;
  }
}

export function loadSoundCueEnabled(): boolean {
  try {
    if (typeof localStorage === 'undefined') return false;
    const raw = localStorage.getItem(SOUND_CUE_STORAGE_KEY);
    return raw === 'true' || raw === '1';
  } catch {
    return false;
  }
}

export function saveSoundCueEnabled(enabled: boolean): void {
  try {
    if (typeof localStorage === 'undefined') return;
    localStorage.setItem(SOUND_CUE_STORAGE_KEY, enabled ? 'true' : 'false');
  } catch {
    // Ignore storage quota or private-mode errors.
  }
}

/**
 * Plays a short synthesized notification tone. Returns `true` when scheduled,
 * or `false` when disabled, muted, or Web Audio is unavailable.
 */
export function playCue(kind: SoundCueKind, opts?: PlayCueOptions): boolean {
  if (opts?.muted) return false;
  const enabled = opts?.enabled ?? loadSoundCueEnabled();
  if (!enabled) return false;

  const ctx = getSharedAudioContext();
  if (!ctx) return false;

  const pattern = CUE_PATTERNS[kind];
  if (!pattern || pattern.length === 0) return false;

  try {
    if (ctx.state === 'suspended' && typeof ctx.resume === 'function') {
      void Promise.resolve(ctx.resume()).catch(() => undefined);
    }
    const baseTime = Number.isFinite(ctx.currentTime) ? ctx.currentTime : 0;
    for (const note of pattern) {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      const start = baseTime + note.offsetSec;
      const attackEnd = start + Math.min(0.01, note.durationSec * 0.25);
      const end = start + note.durationSec;

      osc.type = note.type;
      osc.frequency.setValueAtTime(note.freq, start);

      gain.gain.setValueAtTime(0.0001, start);
      gain.gain.linearRampToValueAtTime(note.gain, attackEnd);
      gain.gain.exponentialRampToValueAtTime(0.0001, end);

      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.onended = () => {
        try {
          osc.disconnect();
          gain.disconnect();
        } catch {
          // Ignore already-disconnected audio nodes.
        }
      };
      osc.start(start);
      osc.stop(end + 0.01);
    }
    return true;
  } catch {
    return false;
  }
}
