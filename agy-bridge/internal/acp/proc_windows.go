//go:build windows

package acp

import (
	"fmt"
	"os/exec"
	"sync"
	"unsafe"

	"golang.org/x/sys/windows"
)

type procHandle struct {
	mu       sync.Mutex
	job      windows.Handle
	closeJob func(windows.Handle) error
}

func configureProcessGroup(_ *exec.Cmd) {}

// Keep native calls together so containment failures can be exercised without
// relying on the machine's Job Object nesting policy.
type jobObjectAPI struct {
	create    func() (windows.Handle, error)
	configure func(windows.Handle) error
	open      func(uint32) (windows.Handle, error)
	assign    func(windows.Handle, windows.Handle) error
	close     func(windows.Handle) error
}

var nativeJobObjectAPI = jobObjectAPI{
	create: func() (windows.Handle, error) { return windows.CreateJobObject(nil, nil) },
	configure: func(job windows.Handle) error {
		var info windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
		info.BasicLimitInformation.LimitFlags = windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
		_, err := windows.SetInformationJobObject(job, windows.JobObjectExtendedLimitInformation,
			uintptr(unsafe.Pointer(&info)), uint32(unsafe.Sizeof(info)))
		return err
	},
	open: func(pid uint32) (windows.Handle, error) {
		return windows.OpenProcess(windows.PROCESS_SET_QUOTA|windows.PROCESS_TERMINATE, false, pid)
	},
	assign: windows.AssignProcessToJobObject,
	close:  windows.CloseHandle,
}

func attachProcessTree(cmd *exec.Cmd) (*procHandle, error) {
	return attachProcessTreeWithAPI(cmd, nativeJobObjectAPI)
}

func attachProcessTreeWithAPI(cmd *exec.Cmd, api jobObjectAPI) (*procHandle, error) {
	if cmd == nil || cmd.Process == nil || cmd.Process.Pid <= 0 {
		return nil, fmt.Errorf("attach process tree: process has not started")
	}
	job, err := api.create()
	if err != nil {
		return nil, fmt.Errorf("create Job Object: %w", err)
	}
	if err := api.configure(job); err != nil {
		_ = api.close(job)
		return nil, fmt.Errorf("configure Job Object: %w", err)
	}
	proc, err := api.open(uint32(cmd.Process.Pid))
	if err != nil {
		_ = api.close(job)
		return nil, fmt.Errorf("open process for Job Object: %w", err)
	}
	defer api.close(proc)
	if err := api.assign(job, proc); err != nil {
		_ = api.close(job)
		return nil, fmt.Errorf("assign process to Job Object: %w", err)
	}
	return &procHandle{job: job, closeJob: api.close}, nil
}

func (h *procHandle) killTree(cmd *exec.Cmd) {
	if h != nil {
		h.mu.Lock()
		job := h.job
		h.mu.Unlock()
		if job != 0 {
			_ = windows.TerminateJobObject(job, 1)
		}
	}
	if cmd != nil && cmd.Process != nil {
		_ = cmd.Process.Kill()
	}
}

func (h *procHandle) release() {
	if h == nil {
		return
	}
	h.mu.Lock()
	job := h.job
	closeJob := h.closeJob
	h.job = 0
	h.mu.Unlock()
	if job != 0 {
		if closeJob == nil {
			closeJob = windows.CloseHandle
		}
		_ = closeJob(job)
	}
}
