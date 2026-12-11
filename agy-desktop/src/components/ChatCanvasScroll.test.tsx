import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../state/useAppStore';
import type { ChatItem, SessionSummary } from '../types/models';
import {
  ChatCanvas,
  STICKY_BOTTOM_THRESHOLD_PX,
  createInitialStickyScrollState,
  markUserDownwardScrollIntent,
  markUserUpwardScrollIntent,
  reconcileScrollEvent,
  recordProgrammaticBottomScroll,
} from './ChatCanvas';

function makeSession(id: string, status: SessionSummary['status'] = 'running'): SessionSummary {
  return {
    session_id: id,
    project_id: 'proj_1',
    cwd: '/repo',
    pool: 'standard',
    title: `Thread ${id}`,
    status,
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
  };
}

function attachMockScrollerGeometry(
  scroller: HTMLDivElement,
  initial: { scrollHeight: number; clientHeight: number; scrollTop: number; clamp?: boolean }
) {
  let scrollHeight = initial.scrollHeight;
  let clientHeight = initial.clientHeight;
  let scrollTop = initial.scrollTop;
  const clamp = initial.clamp ?? true;
  const scrollTopSetter = vi.fn((value: number) => {
    scrollTop = clamp ? Math.max(0, Math.min(value, Math.max(0, scrollHeight - clientHeight))) : value;
  });

  Object.defineProperty(scroller, 'scrollHeight', {
    configurable: true,
    get: () => scrollHeight,
  });
  Object.defineProperty(scroller, 'clientHeight', {
    configurable: true,
    get: () => clientHeight,
  });
  Object.defineProperty(scroller, 'scrollTop', {
    configurable: true,
    get: () => scrollTop,
    set: scrollTopSetter,
  });

  return {
    get scrollHeight() {
      return scrollHeight;
    },
    set scrollHeight(v: number) {
      scrollHeight = v;
    },
    get clientHeight() {
      return clientHeight;
    },
    set clientHeight(v: number) {
      clientHeight = v;
    },
    get scrollTop() {
      return scrollTop;
    },
    setRawScrollTop(v: number) {
      scrollTop = v;
    },
    scrollTopSetter,
  };
}

describe('sticky-bottom pure state machine', () => {
  it('keeps pinned across a large single-frame content jump when scrollTop stays unchanged', () => {
    let state = createInitialStickyScrollState(true);
    state = recordProgrammaticBottomScroll(
      state,
      { scrollTop: 800, scrollHeight: 1200, clientHeight: 400 },
      true,
      true,
      100
    );

    const { nextState, wasProgrammatic } = reconcileScrollEvent(
      state,
      { scrollTop: 800, scrollHeight: 3200, clientHeight: 400 },
      120
    );
    expect(wasProgrammatic).toBe(true);
    expect(nextState.isPinned).toBe(true);

    // Even after the programmatic grace window ends, a layout-only jump (same scrollTop) does not unpin.
    const second = reconcileScrollEvent(
      nextState,
      { scrollTop: 800, scrollHeight: 4800, clientHeight: 400 },
      500
    );
    expect(second.wasProgrammatic).toBe(false);
    expect(second.nextState.isPinned).toBe(true);
  });

  it('keeps pinned when content shrinks and the browser clamps scrollTop downward to the new bottom', () => {
    const state = recordProgrammaticBottomScroll(
      createInitialStickyScrollState(true),
      { scrollTop: 800, scrollHeight: 1200, clientHeight: 400 },
      false,
      true,
      100
    );

    const { nextState } = reconcileScrollEvent(
      state,
      { scrollTop: 450, scrollHeight: 850, clientHeight: 400 },
      400
    );
    expect(nextState.isPinned).toBe(true);
  });

  it('unpins immediately on upward user intent and stays unpinned even when still within threshold', () => {
    let state = recordProgrammaticBottomScroll(
      createInitialStickyScrollState(true),
      { scrollTop: 800, scrollHeight: 1200, clientHeight: 400 },
      true,
      true,
      100
    );

    state = markUserUpwardScrollIntent(state, {
      scrollTop: 800,
      scrollHeight: 1200,
      clientHeight: 400,
    });
    expect(state.isPinned).toBe(false);

    // A tiny 20px upward notch still leaves distanceFromBottom < STICKY_BOTTOM_THRESHOLD_PX, yet must stay unpinned.
    const notch = reconcileScrollEvent(
      state,
      { scrollTop: 780, scrollHeight: 1200, clientHeight: 400 },
      110
    );
    expect(notch.wasProgrammatic).toBe(false);
    expect(notch.nextState.isPinned).toBe(false);
  });

  it('unpins immediately when scrollTop drops during the programmatic grace window (e.g. scrollbar drag)', () => {
    const state = recordProgrammaticBottomScroll(
      createInitialStickyScrollState(true),
      { scrollTop: 800, scrollHeight: 1200, clientHeight: 400 },
      true,
      true,
      100
    );

    const { nextState, wasProgrammatic } = reconcileScrollEvent(
      state,
      { scrollTop: 760, scrollHeight: 1200, clientHeight: 400 },
      120
    );
    expect(wasProgrammatic).toBe(false);
    expect(nextState.isPinned).toBe(false);
  });

  it('ignores upward wheel intent when content fits completely inside the viewport', () => {
    const initial = createInitialStickyScrollState(true);
    const next = markUserUpwardScrollIntent(initial, {
      scrollTop: 0,
      scrollHeight: 400,
      clientHeight: 400,
    });
    expect(next.isPinned).toBe(true);
    expect(next.upwardIntent).toBe(false);
  });

  it('re-pins only when scrolling downward back within threshold', () => {
    let state = markUserUpwardScrollIntent(createInitialStickyScrollState(true), {
      scrollTop: 800,
      scrollHeight: 1200,
      clientHeight: 400,
    });
    state = reconcileScrollEvent(
      state,
      { scrollTop: 200, scrollHeight: 1200, clientHeight: 400 },
      200
    ).nextState;
    expect(state.isPinned).toBe(false);

    // Moving down, still farther than threshold
    state = markUserDownwardScrollIntent(state, {
      scrollTop: 200,
      scrollHeight: 1200,
      clientHeight: 400,
    });
    state = reconcileScrollEvent(
      state,
      { scrollTop: 800 - STICKY_BOTTOM_THRESHOLD_PX - 20, scrollHeight: 1200, clientHeight: 400 },
      250
    ).nextState;
    expect(state.isPinned).toBe(false);

    // Moving down inside threshold re-pins
    state = reconcileScrollEvent(
      state,
      { scrollTop: 800 - STICKY_BOTTOM_THRESHOLD_PX, scrollHeight: 1200, clientHeight: 400 },
      300
    ).nextState;
    expect(state.isPinned).toBe(true);
  });

  it('does not falsely unpin on fractional DPR sub-pixel rounding at the bottom', () => {
    const state = recordProgrammaticBottomScroll(
      createInitialStickyScrollState(true),
      { scrollTop: 799.5, scrollHeight: 1200, clientHeight: 400 },
      true,
      true,
      100
    );
    const { nextState, wasProgrammatic } = reconcileScrollEvent(
      state,
      { scrollTop: 799.2, scrollHeight: 1200, clientHeight: 400 },
      120
    );
    expect(wasProgrammatic).toBe(true);
    expect(nextState.isPinned).toBe(true);
  });
});

describe('ChatCanvas sticky-bottom scrolling integration', () => {
  const origRO = globalThis.ResizeObserver;

  afterEach(() => {
    globalThis.ResizeObserver = origRO;
    useAppStore.getState().dispose();
  });

  function installMockResizeObserver() {
    const callbacks: Array<() => void> = [];
    globalThis.ResizeObserver = class {
      constructor(cb: ResizeObserverCallback) {
        callbacks.push(() => cb([], this as unknown as ResizeObserver));
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    };
    return () => {
      callbacks.forEach((cb) => cb());
    };
  }

  function seedStreamingSession(sessionId = 'sess_sticky', initialItems?: ChatItem[]) {
    const items: ChatItem[] = initialItems ?? [
      {
        kind: 'user_message',
        id: 'u1',
        seq: 1,
        timestamp: '2026-12-11T00:00:00Z',
        turnId: 't1',
        text: 'Explain sticky scrolling',
        attachments: [],
      },
      {
        kind: 'agent_message',
        id: 'a1',
        seq: 2,
        timestamp: '2026-12-11T00:00:01Z',
        text: 'Initial chunk',
        isStreaming: true,
        streamStartedAtMs: 1_000,
        streamActiveDurationMs: 150,
        streamLastChunkAtMs: 1_150,
      },
    ];
    useAppStore.setState({
      demoMode: true,
      activeServerId: 'local',
      activeSessionId: sessionId,
      sessionsByServer: { local: [makeSession(sessionId, 'running')] },
      chatItemsBySession: { [`local::${sessionId}`]: items },
      pendingPermissions: [],
      checkpointsBySession: {},
    });
    return items;
  }

  it('auto-follows streaming growth and ResizeObserver expansions while pinned, including large single-frame jumps', () => {
    const triggerResize = installMockResizeObserver();
    const initialItems = seedStreamingSession();
    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const geo = attachMockScrollerGeometry(scroller, {
      scrollHeight: 400,
      clientHeight: 400,
      scrollTop: 0,
    });

    // Large single-frame streaming burst (400 -> 1800) while pinned at bottom
    geo.scrollHeight = 1800;
    act(() => {
      useAppStore.setState({
        chatItemsBySession: {
          'local::sess_sticky': [
            initialItems[0],
            {
              ...(initialItems[1] as Extract<ChatItem, { kind: 'agent_message' }>),
              text: 'Expanded streaming line\n'.repeat(60),
            },
          ],
        },
      });
    });

    expect(geo.scrollTopSetter).toHaveBeenCalledWith(1800);
    expect(geo.scrollTop).toBe(1400);
    expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();

    // Delayed programmatic scroll event fires after another burst grows height before resize flushes
    geo.scrollHeight = 2500;
    fireEvent.scroll(scroller);

    // ResizeObserver sees content growth and keeps viewport anchored to bottom
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTop).toBe(2100);
    expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();
  });

  it('immediately unpins on upward wheel/touch/keyboard/scroll drag and never snaps back during streaming until returning to bottom', () => {
    const triggerResize = installMockResizeObserver();
    const initialItems = seedStreamingSession();
    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const geo = attachMockScrollerGeometry(scroller, {
      scrollHeight: 1600,
      clientHeight: 400,
      scrollTop: 1200,
    });

    // Establish pinned baseline layout
    act(() => {
      triggerResize();
    });
    geo.scrollTopSetter.mockClear();

    // User scrolls upward with wheel
    fireEvent.wheel(scroller, { deltaY: -120 });
    geo.setRawScrollTop(600);
    fireEvent.scroll(scroller);

    expect(screen.getByTestId('scroll-to-bottom-pill')).toBeInTheDocument();

    // Streaming delta & ResizeObserver expansion must NOT move scrollTop while reading above
    geo.scrollHeight = 2200;
    act(() => {
      useAppStore.setState({
        chatItemsBySession: {
          'local::sess_sticky': [
            initialItems[0],
            {
              ...(initialItems[1] as Extract<ChatItem, { kind: 'agent_message' }>),
              text: 'More streaming output while reading above',
            },
          ],
        },
      });
    });
    act(() => {
      triggerResize();
    });

    expect(geo.scrollTopSetter).not.toHaveBeenCalled();
    expect(geo.scrollTop).toBe(600);
    expect(screen.getByTestId('scroll-unread-count')).toHaveTextContent('1');

    // User manually scrolls downward, still outside threshold: stays unpinned
    geo.setRawScrollTop(1500); // maxTop = 1800, distance = 300
    fireEvent.scroll(scroller);
    geo.scrollHeight = 2400;
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTopSetter).not.toHaveBeenCalled();
    expect(geo.scrollTop).toBe(1500);

    // User manually scrolls back within STICKY_BOTTOM_THRESHOLD_PX (maxTop = 2000, distance = 30)
    geo.setRawScrollTop(1970);
    fireEvent.scroll(scroller);
    expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();

    // Next resize/streaming growth resumes sticky follow automatically
    geo.scrollHeight = 2700;
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTop).toBe(2300);

    // Unpin via touch swipe downward (scrolling viewport upward)
    geo.scrollTopSetter.mockClear();
    fireEvent.touchStart(scroller, { touches: [{ clientY: 200 }] });
    fireEvent.touchMove(scroller, { touches: [{ clientY: 260 }] });
    fireEvent.touchEnd(scroller);
    geo.setRawScrollTop(1900);
    fireEvent.scroll(scroller);

    geo.scrollHeight = 3000;
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTopSetter).not.toHaveBeenCalled();
    expect(geo.scrollTop).toBe(1900);

    // Clicking jump-to-bottom pill snaps to bottom instantly and re-pins
    fireEvent.click(screen.getByTestId('scroll-to-bottom-pill'));
    expect(geo.scrollTop).toBe(2600);
    expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();

    geo.scrollHeight = 3300;
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTop).toBe(2900);

    // Unpin via keyboard PageUp inside scroll container
    geo.scrollTopSetter.mockClear();
    fireEvent.keyDown(scroller, { key: 'PageUp' });
    geo.scrollHeight = 3600;
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTopSetter).not.toHaveBeenCalled();
    expect(geo.scrollTop).toBe(2900);
  });

  it('does not unpin when pressing ArrowUp inside an editable child inside the timeline', () => {
    const triggerResize = installMockResizeObserver();
    seedStreamingSession();
    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const geo = attachMockScrollerGeometry(scroller, {
      scrollHeight: 1600,
      clientHeight: 400,
      scrollTop: 1200,
    });

    const input = document.createElement('textarea');
    scroller.appendChild(input);
    fireEvent.keyDown(input, { key: 'ArrowUp' });
    input.remove();

    geo.scrollHeight = 1900;
    act(() => {
      triggerResize();
    });
    expect(geo.scrollTop).toBe(1500);
  });

  it('re-pins on explicit local prompt send and keeps remote/async incoming messages from yanking when unpinned', () => {
    const initialItems = seedStreamingSession();
    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const geo = attachMockScrollerGeometry(scroller, {
      scrollHeight: 1600,
      clientHeight: 400,
      scrollTop: 1200,
    });

    // User reads earlier messages
    fireEvent.wheel(scroller, { deltaY: -120 });
    geo.setRawScrollTop(400);
    fireEvent.scroll(scroller);
    geo.scrollTopSetter.mockClear();

    // Non-local incoming message arrives (e.g. synced event) -> must NOT yank viewport
    geo.scrollHeight = 1900;
    act(() => {
      useAppStore.setState({
        chatItemsBySession: {
          'local::sess_sticky': [
            ...initialItems,
            {
              kind: 'agent_message',
              id: 'a2_remote',
              seq: 3,
              timestamp: '2026-12-11T00:00:02Z',
              text: 'Follow-up chunk',
              isStreaming: false,
            },
          ],
        },
      });
    });
    expect(geo.scrollTopSetter).not.toHaveBeenCalled();
    expect(geo.scrollTop).toBe(400);

    // Explicit local optimistic prompt send scrolls to bottom and re-pins
    geo.scrollHeight = 2100;
    act(() => {
      useAppStore.setState({
        chatItemsBySession: {
          'local::sess_sticky': [
            ...useAppStore.getState().chatItemsBySession['local::sess_sticky'],
            {
              kind: 'user_message',
              id: 'opt_local_1',
              seq: Number.MAX_SAFE_INTEGER - 1,
              timestamp: '2026-12-11T00:00:03Z',
              turnId: '',
              text: 'Next local question',
              attachments: [],
            },
          ],
        },
      });
    });
    expect(geo.scrollTop).toBe(1700);
    expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();
  });

  it('cancels pending initial hydration scroll when user scrolls manually before messages hydrate', () => {
    seedStreamingSession('sess_one');
    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const geo = attachMockScrollerGeometry(scroller, {
      scrollHeight: 1200,
      clientHeight: 400,
      scrollTop: 0,
    });

    act(() => {
      useAppStore.setState({
        activeSessionId: 'sess_async',
        sessionsByServer: {
          local: [makeSession('sess_one'), makeSession('sess_async', 'idle')],
        },
      });
    });

    // Browser clamping an empty non-overflowing viewport (400/400/0) must NOT cancel pending hydration scroll
    geo.scrollHeight = 400;
    fireEvent.scroll(scroller);

    // Genuine scroll away once overflowing cancels initial hydration scroll
    geo.scrollHeight = 1200;
    geo.setRawScrollTop(0);
    fireEvent.scroll(scroller);
    geo.scrollTopSetter.mockClear();

    geo.scrollHeight = 1500;
    act(() => {
      useAppStore.setState({
        chatItemsBySession: {
          ...useAppStore.getState().chatItemsBySession,
          'local::sess_async': [
            {
              kind: 'user_message',
              id: 'u_hist',
              seq: 1,
              timestamp: '2026-12-11T00:00:00Z',
              turnId: 't_hist',
              text: 'Hydrated turn',
              attachments: [],
            },
          ],
        },
      });
    });
    expect(geo.scrollTopSetter).not.toHaveBeenCalled();
  });

  it('lands at bottom and stays pinned when switching to an unhydrated session whose empty placeholder clamps to 0', () => {
    seedStreamingSession('sess_one');
    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const geo = attachMockScrollerGeometry(scroller, {
      scrollHeight: 1200,
      clientHeight: 400,
      scrollTop: 800,
    });

    act(() => {
      useAppStore.setState({
        activeSessionId: 'sess_two',
        sessionsByServer: {
          local: [makeSession('sess_one'), makeSession('sess_two', 'running')],
        },
      });
    });

    // Empty placeholder does not overflow; browser clamps scrollTop from 800 to 0 and emits scroll
    geo.scrollHeight = 400;
    geo.setRawScrollTop(0);
    fireEvent.scroll(scroller);

    // History arrives
    geo.scrollHeight = 1600;
    act(() => {
      useAppStore.setState({
        chatItemsBySession: {
          ...useAppStore.getState().chatItemsBySession,
          'local::sess_two': [
            {
              kind: 'user_message',
              id: 'u_two',
              seq: 1,
              timestamp: '2026-12-11T00:00:00Z',
              turnId: 't_two',
              text: 'Restored thread',
              attachments: [],
            },
          ],
        },
      });
    });
    expect(geo.scrollTop).toBe(1200);
  });
});
