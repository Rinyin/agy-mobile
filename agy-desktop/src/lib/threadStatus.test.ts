import { beforeEach, describe, expect, it } from 'vitest';
import type { ProjectSummary, SessionSummary } from '../types/models';
import {
  extractWorktreeLabel,
  loadSidebarSortMode,
  matchesThreadSearch,
  orderSessionsWithBranches,
  resolveThreadActivity,
  saveSidebarSortMode,
  SIDEBAR_SORT_STORAGE_KEY,
  THREAD_ACTIVITY_RANK,
} from './threadStatus';

function makeSession(overrides: Partial<SessionSummary> & { session_id: string }): SessionSummary {
  return {
    project_id: 'proj_1',
    cwd: '/repo',
    pool: 'standard',
    title: overrides.session_id,
    status: 'idle',
    model: 'gemini-2.5-pro',
    thinking_level: 'medium',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-10T01:00:00Z',
    updated_at: '2026-12-10T01:00:00Z',
    ...overrides,
  };
}

describe('threadStatus activity ranking, sorting & search', () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  it('ranks activity strictly as approval < failed < running < unread < idle and respects parked state', () => {
    expect(THREAD_ACTIVITY_RANK.approval).toBeLessThan(THREAD_ACTIVITY_RANK.failed);
    expect(THREAD_ACTIVITY_RANK.failed).toBeLessThan(THREAD_ACTIVITY_RANK.running);
    expect(THREAD_ACTIVITY_RANK.running).toBeLessThan(THREAD_ACTIVITY_RANK.unread);
    expect(THREAD_ACTIVITY_RANK.unread).toBeLessThan(THREAD_ACTIVITY_RANK.idle);

    const pendingPerm = makeSession({ session_id: 's_perm', status: 'running' });
    const failed = makeSession({ session_id: 's_fail', status: 'error' });
    const running = makeSession({ session_id: 's_run', status: 'running' });
    const unread = makeSession({ session_id: 's_unread', status: 'idle' });
    const parked = makeSession({ session_id: 's_parked', status: 'running', parked_waiting_subagents: true });

    const ctx = {
      pendingPermissionSessionIds: new Set(['s_perm']),
      unreadSessionIds: new Set(['s_unread']),
    };

    expect(resolveThreadActivity(pendingPerm, ctx)).toBe('approval');
    expect(resolveThreadActivity(failed, ctx)).toBe('failed');
    expect(resolveThreadActivity(running, ctx)).toBe('running');
    expect(resolveThreadActivity(unread, ctx)).toBe('unread');
    expect(resolveThreadActivity(parked, ctx)).toBe('idle');
  });

  it('orders sessions by activity priority vs recency while keeping pinned top and forked branches grouped', () => {
    const sIdleNew = makeSession({ session_id: 'idle_new', updated_at: '2026-12-10T09:00:00Z' });
    const sUnread = makeSession({ session_id: 'unread', updated_at: '2026-12-10T08:00:00Z' });
    const sRun = makeSession({ session_id: 'run', status: 'running', updated_at: '2026-12-10T07:00:00Z' });
    const sRunChild = makeSession({
      session_id: 'run_child',
      parent_session_id: 'run',
      status: 'idle',
      updated_at: '2026-12-10T06:30:00Z',
    });
    const sFail = makeSession({ session_id: 'fail', status: 'error', updated_at: '2026-12-10T06:00:00Z' });
    const sAppr = makeSession({
      session_id: 'appr',
      status: 'waiting_permission',
      updated_at: '2026-12-10T05:00:00Z',
    });

    const ctx = { unreadSessionIds: new Set(['unread']) };
    const byActivity = orderSessionsWithBranches(
      [sIdleNew, sUnread, sRun, sRunChild, sFail, sAppr],
      'activity',
      ctx
    );
    expect(byActivity.map((s) => s.session_id)).toEqual([
      'appr',
      'fail',
      'run',
      'run_child',
      'unread',
      'idle_new',
    ]);

    const byRecent = orderSessionsWithBranches([sIdleNew, sFail, sAppr], 'recent', ctx);
    expect(byRecent.map((s) => s.session_id)).toEqual(['idle_new', 'fail', 'appr']);
  });

  it('fuzzy-matches threads across title, project name, git branch, and worktree slug', () => {
    const proj: ProjectSummary = {
      id: 'proj_1',
      name: 'agy-mobile',
      path: '/www/agy-mobile',
      git_branch: 'feat/worktree-ui',
      dirty_count: 2,
      active_sessions: 1,
    };
    const sess = makeSession({
      session_id: 'sess_wt',
      title: 'Fix auth handshake',
      worktree_path: '/www/agy-mobile/.worktrees/fix-auth',
    });

    expect(extractWorktreeLabel(sess.worktree_path)).toBe('fix-auth');
    expect(matchesThreadSearch(sess, 'fah', proj)).toBe(true); // camel/word subsequence on title
    expect(matchesThreadSearch(sess, 'worktree-ui', proj)).toBe(true); // project git_branch
    expect(matchesThreadSearch(sess, 'fix-auth', proj)).toBe(true); // worktree slug
    expect(matchesThreadSearch(sess, 'nonexistent_zzz', proj)).toBe(false);
  });

  it('persists sidebar sort mode in localStorage safely', () => {
    expect(loadSidebarSortMode()).toBe('recent');
    saveSidebarSortMode('activity');
    expect(window.localStorage.getItem(SIDEBAR_SORT_STORAGE_KEY)).toBe('activity');
    expect(loadSidebarSortMode()).toBe('activity');
  });
});
