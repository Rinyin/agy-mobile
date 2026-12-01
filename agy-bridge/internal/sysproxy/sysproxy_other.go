//go:build !windows

package sysproxy

import "os"

func detectSystemProxy() (EffectiveProxy, error) {
	return detectEnvProxy(os.Getenv), nil
}
