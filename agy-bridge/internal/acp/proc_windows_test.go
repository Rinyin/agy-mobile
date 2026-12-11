//go:build windows

package acp

import (
	"errors"
	"os"
	"os/exec"
	"reflect"
	"testing"
	"time"

	"golang.org/x/sys/windows"
)

func testJobObjectAPI(failAt string, failure error, closed *[]windows.Handle) jobObjectAPI {
	return jobObjectAPI{
		create: func() (windows.Handle, error) {
			if failAt == "create" {
				return 0, failure
			}
			return 10, nil
		},
		configure: func(windows.Handle) error {
			if failAt == "configure" {
				return failure
			}
			return nil
		},
		open: func(uint32) (windows.Handle, error) {
			if failAt == "open" {
				return 0, failure
			}
			return 20, nil
		},
		assign: func(windows.Handle, windows.Handle) error {
			if failAt == "assign" {
				return failure
			}
			return nil
		},
		close: func(h windows.Handle) error {
			*closed = append(*closed, h)
			return nil
		},
	}
}

func TestAttachProcessTreeFailsClosed(t *testing.T) {
	failure := errors.New("injected Job Object failure")
	for _, tc := range []struct {
		stage string
		want  []windows.Handle
	}{
		{"create", nil}, {"configure", []windows.Handle{10}},
		{"open", []windows.Handle{10}}, {"assign", []windows.Handle{10, 20}},
	} {
		t.Run(tc.stage, func(t *testing.T) {
			var closed []windows.Handle
			api := testJobObjectAPI(tc.stage, failure, &closed)
			handle, err := attachProcessTreeWithAPI(&exec.Cmd{Process: &os.Process{Pid: 123}}, api)
			if handle != nil || !errors.Is(err, failure) {
				t.Fatalf("attachment = %v, %v; want no handle and failure", handle, err)
			}
			if !reflect.DeepEqual(closed, tc.want) {
				t.Fatalf("closed handles = %v, want %v", closed, tc.want)
			}
		})
	}
	if handle, err := attachProcessTreeWithAPI(nil, jobObjectAPI{}); handle != nil || err == nil {
		t.Fatalf("unstarted process accepted: %v, %v", handle, err)
	}
}

func TestAttachProcessTreeReleasesHandlesOnce(t *testing.T) {
	var closed []windows.Handle
	handle, err := attachProcessTreeWithAPI(&exec.Cmd{Process: &os.Process{Pid: 123}}, testJobObjectAPI("", nil, &closed))
	if err != nil || handle == nil {
		t.Fatalf("attachment failed: %v", err)
	}
	handle.release()
	handle.release()
	if !reflect.DeepEqual(closed, []windows.Handle{20, 10}) {
		t.Fatalf("closed handles = %v; want process then one job close", closed)
	}
}

func TestJobObjectChild(t *testing.T) {
	if os.Getenv("AGY_W3_JOB_OBJECT_CHILD") != "1" {
		return
	}
	time.Sleep(time.Minute)
	os.Exit(0)
}

func TestStartProcessRPCReapsJobObjectFailure(t *testing.T) {
	failure := errors.New("injected Job Object failure")
	for _, stage := range []string{"create", "configure", "open", "assign"} {
		t.Run(stage, func(t *testing.T) {
			cmd := exec.Command(os.Args[0], "-test.run=^TestJobObjectChild$")
			cmd.Env = append(os.Environ(), "AGY_W3_JOB_OBJECT_CHILD=1")
			var closed []windows.Handle
			client, err := startProcessRPCWithAttachment(cmd, RPCOptions{}, func(started *exec.Cmd) (*procHandle, error) {
				return attachProcessTreeWithAPI(started, testJobObjectAPI(stage, failure, &closed))
			})
			if client != nil || !errors.Is(err, failure) {
				t.Fatalf("startup = %v, %v; want no client and failure", client, err)
			}
			if cmd.ProcessState == nil || !cmd.ProcessState.Exited() || cmd.ProcessState.Success() {
				t.Fatalf("child not killed and reaped: %v", cmd.ProcessState)
			}
		})
	}
}
