//go:build !android || !cgo

package core

import (
	"fmt"
	"syscall"
)

func networkControl(handle int64) func(string, string, syscall.RawConn) error {
	return func(_, _ string, _ syscall.RawConn) error { return fmt.Errorf("Android network binding unavailable") }
}
