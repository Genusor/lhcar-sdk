//go:build android && cgo

package core

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
#include <errno.h>
static int bind_network(uint64_t handle, int fd) {
 if (android_setsocknetwork((net_handle_t)handle, fd) == 0) return 0;
 return errno ? errno : EIO;
}
*/
import "C"
import (
	"fmt"
	"syscall"
)

func networkControl(handle int64) func(string, string, syscall.RawConn) error {
	return func(_, _ string, raw syscall.RawConn) error {
		var bindErr error
		err := raw.Control(func(fd uintptr) {
			if n := C.bind_network(C.uint64_t(handle), C.int(fd)); n != 0 {
				bindErr = fmt.Errorf("android_setsocknetwork: %w", syscall.Errno(n))
			}
		})
		if err != nil {
			return err
		}
		return bindErr
	}
}
