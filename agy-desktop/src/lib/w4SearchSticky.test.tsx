import { useRef } from 'react';
import { act, fireEvent, render } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as tauri from '../api/tauri';
import { BridgeApiError, bridgeClient } from '../api/bridgeClient';
import { ChatCanvas } from '../components/ChatCanvas';
import { useAppStore } from '../state/useAppStore';
import { useStickyPromptClip } from './useStickyPromptClip';

function seedConnectedServer(serverId = 'srv_search') {
  useAppStore.getState().dispose();
  useAppStore.setState({
    demoMode: false,
    activeServerId: serverId,
    unsupportedCapabilitiesByServer: {},
    servers: [
      {
        id: serverId,
        isLocal: true,
        name: 'PC',
        baseUrl: 'http://127.0.0.1:18787',
        remoteUrl: '',
        token: 'tok_w4',
        bypassProxy: true,
        pairingUri: '',
        connectionState: 'connected',
        latencyMs: 1,
        platform: 'linux',
        info: null,
        proxyStatus: null,
        lastAckedSeq: 0,
        error: null,
      },
    ],
  });
}

describe('cross-session searchSessions client & store action', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    seedConnectedServer();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('short-circuits empty/whitespace queries with zero network calls', async () => {
    const httpSpy = vi.spyOn(tauri, 'bridgeHttpRequest');
    const res = await useAppStore.getState().searchSessions('srv_search', '   \t\n  ');
    expect(res).toEqual({ query: '', results: [], truncated: false });
    expect(httpSpy).not.toHaveBeenCalled();
  });

  it('returns parsed hits, forwards params, and clamps limit to 50', async () => {
    const httpSpy = vi.spyOn(tauri, 'bridgeHttpRequest').mockResolvedValue({
      status: 200,
      content_type: 'application/json',
      body: JSON.stringify({
        query: 'worktree',
        results: [
          {
            session_id: 's1',
            project_id: 'p1',
            title: 'Worktree isolation',
            archived: false,
            pinned: true,
            match_source: 'message',
            seq: 42,
            snippet: '…verified worktree cleanup…',
            updated_at: '2026-12-11T06:00:00Z',
          },
        ],
        truncated: true,
      }),
    });

    const res = await useAppStore
      .getState()
      .searchSessions('srv_search', '  worktree ', { limit: 99, includeArchived: true });

    expect(httpSpy).toHaveBeenCalledTimes(1);
    const reqUrl = httpSpy.mock.calls[0][0].url;
    expect(reqUrl).toContain('/api/v1/sessions/search');
    expect(reqUrl).toContain('q=worktree');
    expect(reqUrl).toContain('limit=50');
    expect(reqUrl).toContain('include_archived=true');
    expect(res.truncated).toBe(true);
    expect(res.results).toHaveLength(1);
    expect(res.results[0]).toMatchObject({ session_id: 's1', match_source: 'message', seq: 42 });
  });

  it('records sessionSearch unsupported capability on 404 and skips repeat requests', async () => {
    const httpSpy = vi.spyOn(tauri, 'bridgeHttpRequest').mockResolvedValue({
      status: 404,
      content_type: 'text/plain',
      body: '404 page not found',
    });

    const first = await useAppStore.getState().searchSessions('srv_search', 'diff');
    expect(first).toEqual({ query: 'diff', results: [], truncated: false, unsupported: true });
    expect(useAppStore.getState().unsupportedCapabilitiesByServer.srv_search?.sessionSearch).toBe(
      true
    );

    const second = await useAppStore.getState().searchSessions('srv_search', 'checkpoint');
    expect(second).toEqual({
      query: 'checkpoint',
      results: [],
      truncated: false,
      unsupported: true,
    });
    expect(httpSpy).toHaveBeenCalledTimes(1);
  });

  it('propagates 500 server errors without flipping the unsupported flag', async () => {
    vi.spyOn(tauri, 'bridgeHttpRequest').mockResolvedValue({
      status: 500,
      content_type: 'application/json',
      body: JSON.stringify({ error: 'database busy' }),
    });

    await expect(useAppStore.getState().searchSessions('srv_search', 'diff')).rejects.toBeInstanceOf(
      BridgeApiError
    );
    expect(
      useAppStore.getState().unsupportedCapabilitiesByServer.srv_search?.sessionSearch
    ).toBeUndefined();
  });

  it('rejects pre-aborted AbortSignal without dispatching HTTP request', async () => {
    const httpSpy = vi.spyOn(tauri, 'bridgeHttpRequest');
    const controller = new AbortController();
    controller.abort();

    await expect(
      bridgeClient.searchSessions(
        { id: 'srv_search', baseUrl: 'http://127.0.0.1:18787', token: 'tok', bypassProxy: true },
        { q: 'diff', signal: controller.signal }
      )
    ).rejects.toMatchObject({ name: 'AbortError' });
    expect(httpSpy).not.toHaveBeenCalled();
  });
});

describe('useStickyPromptClip & compact viewport sticky disable', () => {
  const originalRO = globalThis.ResizeObserver;

  afterEach(() => {
    globalThis.ResizeObserver = originalRO;
    vi.restoreAllMocks();
  });

  function StickyHarness({ enabled = true }: { enabled?: boolean }) {
    const scrollRef = useRef<HTMLDivElement>(null);
    useStickyPromptClip(scrollRef, 's1', 1, enabled);
    return (
      <div ref={scrollRef} data-testid="scroller">
        <section data-turn-section="">
          <div data-sticky-prompt="" data-testid="prompt">
            Prompt
          </div>
          <div data-sticky-body="" data-testid="body">
            Body
          </div>
        </section>
      </div>
    );
  }

  it('computes stuck clip immediately and clears it when viewport shrinks below 280px via ResizeObserver', () => {
    let roCallback: (() => void) | null = null;
    let containerHeight = 520;
    const rafQueue: FrameRequestCallback[] = [];
    const flushRaf = () => {
      while (rafQueue.length > 0) {
        rafQueue.shift()?.(0);
      }
    };
    const origRaf = window.requestAnimationFrame;
    window.requestAnimationFrame = (cb) => {
      rafQueue.push(cb);
      return rafQueue.length;
    };
    globalThis.ResizeObserver = class {
      constructor(cb: ResizeObserverCallback) {
        roCallback = () => cb([], this as unknown as ResizeObserver);
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    };

    try {
      const { getByTestId, rerender } = render(<StickyHarness enabled />);
      const scroller = getByTestId('scroller');
      const prompt = getByTestId('prompt');
      const body = getByTestId('body');
      vi.spyOn(scroller, 'getBoundingClientRect').mockImplementation(
        () => ({ top: 100, bottom: 100 + containerHeight, height: containerHeight }) as DOMRect
      );
      vi.spyOn(prompt, 'getBoundingClientRect').mockReturnValue({
        top: 101,
        bottom: 160,
        height: 59,
      } as DOMRect);
      vi.spyOn(body, 'getBoundingClientRect').mockReturnValue({
        top: 120,
        bottom: 600,
        height: 480,
      } as DOMRect);

      // Re-run with mocked tall rect via ResizeObserver
      act(() => {
        roCallback?.();
        flushRaf();
      });
      expect(prompt.dataset.stuck).toBe('true');
      expect(body.style.getPropertyValue('--sticky-prompt-clip')).toBe('40');

      // Shrink below MIN_STICKY_VIEWPORT_HEIGHT_PX (280px)
      containerHeight = 220;
      act(() => {
        roCallback?.();
        flushRaf();
      });
      expect(prompt.dataset.stuck).toBe('false');
      expect(body.style.getPropertyValue('--sticky-prompt-clip')).toBe('0');

      // Restoring tall viewport works and disabling clears cleanly
      containerHeight = 520;
      act(() => {
        roCallback?.();
        flushRaf();
      });
      expect(prompt.dataset.stuck).toBe('true');
      rerender(<StickyHarness enabled={false} />);
      expect(prompt.dataset.stuck).toBe('false');
    } finally {
      window.requestAnimationFrame = origRaf;
    }
  });

  it('disables sticky prompt attribute in ChatCanvas when scroll viewport height is under 280px', () => {
    useAppStore.getState().dispose();
    useAppStore.setState({
      demoMode: true,
      activeServerId: 'local',
      activeSessionId: 'sess_short',
      sessionsByServer: {
        local: [
          {
            session_id: 'sess_short',
            project_id: 'proj_1',
            cwd: '/repo',
            pool: 'standard',
            title: 'Short viewport thread',
            status: 'idle',
            model: 'm',
            thinking_level: 'medium',
            mode: 'default',
            subagent_count: 0,
            running_subagent_count: 0,
            has_swarm: false,
            swarm_working_count: 0,
            swarm_member_count: 0,
            created_at: '2026-12-11T00:00:00Z',
            updated_at: '2026-12-11T00:00:00Z',
          },
        ],
      },
      chatItemsBySession: {
        'local::sess_short': [
          {
            kind: 'user_message',
            id: 'u1',
            seq: 1,
            timestamp: '2026-12-11T00:00:00Z',
            turnId: 't1',
            text: 'First prompt',
            attachments: [],
          },
          {
            kind: 'agent_message',
            id: 'a1',
            seq: 2,
            timestamp: '2026-12-11T00:00:01Z',
            text: 'Assistant reply',
            isStreaming: false,
          },
        ],
      },
      pendingPermissions: [],
      checkpointsBySession: {},
    });

    const { container } = render(<ChatCanvas />);
    expect(container.querySelector('[data-sticky-prompt]')).not.toBeNull();

    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    Object.defineProperty(scroller, 'clientHeight', { configurable: true, value: 230 });
    Object.defineProperty(scroller, 'scrollHeight', { configurable: true, value: 600 });
    fireEvent.scroll(scroller);
    expect(container.querySelector('[data-sticky-prompt]')).toBeNull();
  });
});
