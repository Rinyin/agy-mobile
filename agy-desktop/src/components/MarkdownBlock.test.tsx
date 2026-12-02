import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient, BridgeApiError } from '../api/bridgeClient';
import { PROJECT_FILTER_ALL, PROJECT_FILTER_NONE, useAppStore } from '../state/useAppStore';
import type { ManagedServer, ProjectSummary, SessionSummary } from '../types/models';
import { MarkdownBlock } from './MarkdownBlock';
import { RightPane } from './RightPane';
import { ToastHost } from './ToastHost';

function makeServer(id: string): ManagedServer {
  return {
    id,
    isLocal: id === 'local',
    name: 'This PC',
    baseUrl: 'http://127.0.0.1:18787',
    remoteUrl: 'http://127.0.0.1:18787',
    token: 'tok_test',
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 2,
    platform: 'windows/amd64',
    info: null,
    proxyStatus: null,
    lastAckedSeq: 0,
    error: null,
  };
}

function makeSession(sessionId: string, projectId: string): SessionSummary {
  return {
    session_id: sessionId,
    project_id: projectId,
    cwd: 'C:\\Users\\Rinyi\\Documents\\agy-mobile',
    pool: 'standard',
    title: 'File links test',
    status: 'idle',
    model: 'gemini-2.5-pro',
    thinking_level: 'medium',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-01T10:00:00Z',
    updated_at: '2026-12-01T10:00:00Z',
  };
}

const PROJECTS: ProjectSummary[] = [
  {
    id: 'proj_agy',
    name: 'agy-mobile',
    path: 'C:\\Users\\Rinyi\\Documents\\agy-mobile',
    git_branch: 'dev',
    dirty_count: 1,
    active_sessions: 1,
  },
  {
    id: 'proj_api',
    name: 'cloud-gateway',
    path: 'C:\\Users\\Rinyi\\Documents\\cloud-gateway',
    git_branch: 'main',
    dirty_count: 0,
    active_sessions: 0,
  },
];

describe('MarkdownBlock File Links & RightPane Inspector Integration', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    useAppStore.setState({
      demoMode: false,
      rightPaneOpen: false,
      rightPaneTab: 'diff',
      rightPaneLoading: false,
      servers: [makeServer('local')],
      activeServerId: 'local',
      projectsByServer: { local: PROJECTS },
      sessionsByServer: { local: [makeSession('sess_1', 'proj_agy')] },
      activeSessionId: 'sess_1',
      selectedProjectFilter: PROJECT_FILTER_ALL,
      draftProjectId: PROJECT_FILTER_NONE,
      fileTreeByPath: {},
      workspaceFileIndex: [],
      currentTreePath: '',
      selectedFile: null,
      selectedFileHighlight: null,
      selectedFileFocusNonce: 0,
      toasts: [],
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('opens RightPane Files tab, loads file via Bridge API, highlights #Lstart-Lend, and scrolls into view', async () => {
    const sampleContent = [
      'line 1: import React from "react";',
      'line 2: export function hello() {',
      'line 3:   const msg = "hi";',
      'line 4:   return msg;',
      'line 5: }',
    ].join('\n');

    const getFileSpy = vi.spyOn(bridgeClient, 'getProjectFile').mockResolvedValue({
      project_id: 'proj_agy',
      path: 'agy-desktop/src/Hello.ts',
      content: sampleContent,
      is_binary: false,
      truncated: false,
      size: sampleContent.length,
      language: 'typescript',
      message: '',
    });
    vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_agy',
      path: 'agy-desktop/src',
      entries: [
        { name: 'Hello.ts', path: 'agy-desktop/src/Hello.ts', is_dir: false, size: 120, modified_at: '' },
      ],
    });
    const scrollSpy = vi.spyOn(HTMLElement.prototype, 'scrollIntoView').mockImplementation(() => {});

    render(
      <>
        <MarkdownBlock text="Check [Hello.ts](file:///C:/Users/Rinyi/Documents/agy-mobile/agy-desktop/src/Hello.ts#L3-L4) for details." />
        <RightPane />
        <ToastHost />
      </>
    );

    const link = screen.getByRole('link', { name: 'Hello.ts' });
    // Raw file:// URL must NEVER be exposed on the live DOM href
    expect(link.getAttribute('href')).toBe('#file-preview');
    expect(link.getAttribute('data-file-href')).toBe(
      'file:///C:/Users/Rinyi/Documents/agy-mobile/agy-desktop/src/Hello.ts#L3-L4'
    );

    // Click must prevent default browser navigation
    const notCancelled = fireEvent.click(link);
    expect(notCancelled).toBe(false);

    await waitFor(() => {
      expect(getFileSpy).toHaveBeenCalledWith(
        expect.objectContaining({ id: 'local' }),
        'proj_agy',
        'agy-desktop/src/Hello.ts'
      );
      expect(useAppStore.getState().rightPaneOpen).toBe(true);
      expect(useAppStore.getState().rightPaneTab).toBe('files');
      expect(screen.getByTestId('file-preview-header')).toHaveTextContent('agy-desktop/src/Hello.ts');
    });

    expect(screen.getByTestId('file-preview-line-badge')).toHaveTextContent('L3-L4');

    const previewPane = screen.getByTestId('file-preview-pane');
    expect(previewPane.querySelector('[data-line-number="2"]')?.getAttribute('data-highlighted')).toBeNull();
    expect(previewPane.querySelector('[data-line-number="3"]')?.getAttribute('data-highlighted')).toBe('true');
    expect(previewPane.querySelector('[data-line-number="4"]')?.getAttribute('data-highlighted')).toBe('true');
    expect(previewPane.querySelector('[data-line-number="5"]')?.getAttribute('data-highlighted')).toBeNull();

    expect(scrollSpy).toHaveBeenCalled();
  });

  it('auto-switches RightPane sub-tab from Git Log back to Files when clicking a file link', async () => {
    useAppStore.setState({
      rightPaneOpen: true,
      rightPaneTab: 'files',
    });

    vi.spyOn(bridgeClient, 'getProjectFile').mockResolvedValue({
      project_id: 'proj_agy',
      path: 'AGENTS.md',
      content: '# AGENTS\nLine 2\nLine 3',
      is_binary: false,
      truncated: false,
      size: 24,
      language: 'markdown',
      message: '',
    });
    vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_agy',
      path: '',
      entries: [],
    });

    render(
      <>
        <MarkdownBlock text="Read [AGENTS.md](./AGENTS.md#L2)." />
        <RightPane />
      </>
    );

    // User switches sub-tab to Git Log first
    fireEvent.click(screen.getByRole('button', { name: 'Git Log' }));
    expect(screen.queryByTestId('file-preview-pane')).toBeNull();

    // Clicking the relative file link switches back to Files and opens AGENTS.md at L2
    fireEvent.click(screen.getByRole('link', { name: 'AGENTS.md' }));

    await waitFor(() => {
      expect(screen.getByTestId('file-preview-pane')).toBeInTheDocument();
      expect(screen.getByTestId('file-preview-header')).toHaveTextContent('AGENTS.md');
      expect(screen.getByTestId('file-preview-line-badge')).toHaveTextContent('L2');
    });
  });

  it('resolves relative file links against draftProjectId in zero-session draft mode and cross-project file:// links', async () => {
    useAppStore.setState({
      activeSessionId: null,
      draftProjectId: 'proj_api',
    });

    const getFileSpy = vi.spyOn(bridgeClient, 'getProjectFile').mockResolvedValue({
      project_id: 'proj_api',
      path: 'src/server.ts',
      content: 'export const port = 8080;',
      is_binary: false,
      truncated: false,
      size: 25,
      language: 'typescript',
      message: '',
    });
    vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_api',
      path: 'src',
      entries: [],
    });

    render(
      <>
        <MarkdownBlock text="Open [server.ts](src/server.ts) or [AGENTS.md](file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md)" />
        <RightPane />
      </>
    );

    fireEvent.click(screen.getByRole('link', { name: 'server.ts' }));
    await waitFor(() => {
      expect(getFileSpy).toHaveBeenCalledWith(
        expect.objectContaining({ id: 'local' }),
        'proj_api',
        'src/server.ts'
      );
    });

    getFileSpy.mockResolvedValueOnce({
      project_id: 'proj_agy',
      path: 'AGENTS.md',
      content: '# Rules',
      is_binary: false,
      truncated: false,
      size: 7,
      language: 'markdown',
      message: '',
    });

    fireEvent.click(screen.getByRole('link', { name: 'AGENTS.md' }));
    await waitFor(() => {
      expect(getFileSpy).toHaveBeenCalledWith(
        expect.objectContaining({ id: 'local' }),
        'proj_agy',
        'AGENTS.md'
      );
      expect(within(screen.getByTestId('file-preview-header')).getByText('agy-mobile')).toBeInTheDocument();
    });
  });

  it('blocks .gemini, .gemini., .. traversal, and out-of-workspace links with clear toasts and zero Bridge calls', async () => {
    const getFileSpy = vi.spyOn(bridgeClient, 'getProjectFile');

    render(
      <>
        <MarkdownBlock
          text={[
            '[creds](file:///C:/Users/Rinyi/.gemini/oauth_creds.json)',
            '[ntfs](file:///C:/Users/Rinyi/.gemini./oauth_creds.json)',
            '[trav](../outside/secret.txt)',
            '[outside](file:///C:/Windows/win.ini)',
          ].join(' | ')}
        />
        <ToastHost />
      </>
    );

    fireEvent.click(screen.getByRole('link', { name: 'creds' }));
    await waitFor(() => {
      expect(screen.getByText('File link blocked (agy ToS)')).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole('link', { name: 'ntfs' }));
    fireEvent.click(screen.getByRole('link', { name: 'trav' }));
    await waitFor(() => {
      expect(screen.getByText('Blocked unsafe file path')).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole('link', { name: 'outside' }));
    await waitFor(() => {
      expect(screen.getByText('File outside authorized workspaces')).toBeInTheDocument();
    });

    expect(getFileSpy).not.toHaveBeenCalled();
    expect(useAppStore.getState().rightPaneOpen).toBe(false);
  });

  it('keeps https:// external links opening safely externally and strips javascript:/file:// images', () => {
    const onOpenFileLink = vi.fn();
    const { container } = render(
      <MarkdownBlock
        text="Docs: [Antigravity](https://antigravity.google/docs) | [XSS](javascript:alert(1)) | ![secret](file:///C:/Users/Rinyi/secret.png)"
        onOpenFileLink={onOpenFileLink}
      />
    );

    const ext = screen.getByRole('link', { name: 'Antigravity' });
    expect(ext).toHaveAttribute('href', 'https://antigravity.google/docs');
    expect(ext).toHaveAttribute('target', '_blank');
    expect(ext).toHaveAttribute('rel', 'noopener noreferrer');

    // javascript: link is rendered inert as a <span>, never an <a>
    expect(screen.queryByRole('link', { name: 'XSS' })).toBeNull();
    expect(screen.getByText('XSS').tagName).toBe('SPAN');

    // file:// image is omitted (never rendered with file:// or empty src)
    expect(container.querySelector('img')).toBeNull();
    expect(onOpenFileLink).not.toHaveBeenCalled();
  });

  it('shows a non-intrusive toast and clears loading state if Bridge returns an error', async () => {
    vi.spyOn(bridgeClient, 'getProjectFile').mockRejectedValue(
      new BridgeApiError(404, 'NOT_FOUND', 'file does not exist')
    );

    render(
      <>
        <MarkdownBlock text="Open [missing.ts](./missing.ts)" />
        <ToastHost />
      </>
    );

    fireEvent.click(screen.getByRole('link', { name: 'missing.ts' }));

    await waitFor(() => {
      expect(screen.getByText('Failed to open file')).toBeInTheDocument();
      expect(screen.getByText('file does not exist')).toBeInTheDocument();
      expect(useAppStore.getState().rightPaneLoading).toBe(false);
    });
  });
});
