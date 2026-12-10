import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../../App';
import { useAppStore } from '../../state/useAppStore';

describe('CommandPalette & ShortcutCheatsheetModal integration', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    window.localStorage.clear();
    window.history.replaceState({}, '', '/?demo=1&theme=light');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('opens Quick File Open via Ctrl+P, supports prefix chips, IME Enter guard, and >18 results', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
    });

    // Seed 30 workspace files to prove the old 18-item cap is gone
    const manyFiles = Array.from({ length: 30 }, (_, i) => `src/modules/feature_${i + 1}.ts`);
    act(() => {
      useAppStore.setState({ workspaceFileIndex: manyFiles });
    });

    // Ctrl+P opens Command Palette directly in Files scope
    fireEvent.keyDown(window, { key: 'p', code: 'KeyP', ctrlKey: true });
    const dialog = screen.getByRole('dialog', { name: 'Command Palette' });
    expect(dialog).toBeInTheDocument();

    const filesTab = within(dialog).getByRole('tab', { name: /Files/i });
    expect(filesTab).toHaveAttribute('aria-selected', 'true');
    expect(within(dialog).getByTestId('palette-result-count')).toHaveTextContent('30 results');
    expect(within(dialog).getAllByRole('option')).toHaveLength(30);

    // IME composition Enter MUST NOT execute the active option or close palette
    const searchInput = within(dialog).getByLabelText('Command palette search');
    fireEvent.keyDown(searchInput, { key: 'Enter', isComposing: true, keyCode: 229 });
    expect(screen.getByRole('dialog', { name: 'Command Palette' })).toBeInTheDocument();

    // Typing `>` switches scope to Commands
    fireEvent.change(searchInput, { target: { value: '>shortcuts' } });
    const commandsTab = within(dialog).getByRole('tab', { name: /Commands/i });
    expect(commandsTab).toHaveAttribute('aria-selected', 'true');

    // Pressing Enter (non-IME) runs "Open Keyboard Shortcuts Cheatsheet"
    fireEvent.keyDown(searchInput, { key: 'Enter' });
    expect(screen.queryByRole('dialog', { name: 'Command Palette' })).not.toBeInTheDocument();
    expect(screen.getByRole('dialog', { name: 'Keyboard Shortcuts' })).toBeInTheDocument();
  });

  it('opens ShortcutCheatsheetModal with "?" outside inputs, filters shortcuts, and closes cleanly on Esc', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
    });

    // '?' when focus is on body opens shortcuts modal
    fireEvent.keyDown(document.body, { key: '?', code: 'Slash', shiftKey: true });
    const modal = screen.getByRole('dialog', { name: 'Keyboard Shortcuts' });
    expect(modal).toBeInTheDocument();

    const filterInput = within(modal).getByLabelText('Filter keyboard shortcuts');
    fireEvent.change(filterInput, { target: { value: 'terminal' } });
    expect(within(modal).getByText('Toggle Terminal Drawer')).toBeInTheDocument();
    expect(within(modal).queryByText('Open Settings')).not.toBeInTheDocument();

    // IME Esc inside filter input must not close modal
    fireEvent.keyDown(filterInput, { key: 'Escape', isComposing: true, keyCode: 229 });
    expect(screen.getByRole('dialog', { name: 'Keyboard Shortcuts' })).toBeInTheDocument();

    // Normal Esc closes modal
    fireEvent.keyDown(filterInput, { key: 'Escape' });
    expect(screen.queryByRole('dialog', { name: 'Keyboard Shortcuts' })).not.toBeInTheDocument();
  });
});
