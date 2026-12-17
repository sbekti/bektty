package main

// #include <stdlib.h>
import "C"

// The C API that jni.c wraps. Strings are copied in. Returned strings are allocated with malloc for
// the caller to free. Failures return 0, -1, or NULL, and their details go to Android's log.

//export bekttyStart
func bekttyStart(dir, hostname *C.char) C.int {
	return result(start(C.GoString(dir), C.GoString(hostname)))
}

//export bekttyStop
func bekttyStop() { stop() }

//export bekttyStatus
func bekttyStatus() *C.char { return C.CString(statusJSON()) }

//export bekttyLogin
func bekttyLogin() *C.char {
	url, err := login()
	if err != nil {
		logf("bektty: login: %v", err)
		return nil
	}
	return C.CString(url)
}

//export bekttyConfigure
func bekttyConfigure(hostname *C.char, subnetRoutes, dns, online C.int) C.int {
	return result(configure(C.GoString(hostname), subnetRoutes != 0, dns != 0, online != 0))
}

//export bekttyLogout
func bekttyLogout() C.int { return result(logout()) }

//export bekttyRoute
func bekttyRoute(address, local *C.char) *C.char {
	ip := route(C.GoString(address), C.GoString(local))
	if ip == "" {
		return nil
	}
	return C.CString(ip)
}

//export bekttyForward
func bekttyForward(host *C.char, port C.int) C.int {
	local, err := forward(C.GoString(host), int(port))
	if err != nil {
		logf("bektty: forward: %v", err)
		return -1
	}
	return C.int(local)
}

//export bekttyCloseForward
func bekttyCloseForward(local C.int) { closeForward(int(local)) }

func result(err error) C.int {
	if err != nil {
		logf("bektty: %v", err)
		return 0
	}
	return 1
}
