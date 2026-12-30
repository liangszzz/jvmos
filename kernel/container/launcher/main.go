// The program that puts a jvmos machine where a container's JVM would be. One static binary, by the name it is called:
//
//	java        the launcher: takes the arguments of the java command and runs them in a jvmos machine (QEMU/KVM)
//	jvmos       a look into the running machine: kubectl exec POD -- jvmos threads
//	jvmos-runc  an OCI runtime around runc: puts the launcher in place of the java command of an ordinary image
//
// Everything else it needs (QEMU, the kernel, the root image) is in the directory JVMOS_HOME (/opt/jvmos).
package main

import (
	"fmt"
	"os"
	"path/filepath"
)

func home() string {
	if h := os.Getenv("JVMOS_HOME"); h != "" {
		return h
	}
	return "/opt/jvmos"
}

func say(format string, a ...any) { fmt.Fprintf(os.Stderr, "jvmos: "+format+"\n", a...) }
func die(format string, a ...any) {
	say(format, a...)
	os.Exit(1)
}

func main() {
	switch name := filepath.Base(os.Args[0]); name {
	case "jvmos":
		os.Exit(inspect(os.Args[1:]))
	case "jvmos-runc":
		runtimeMain(os.Args[1:])
	default:
		os.Exit(launch(os.Args[1:]))
	}
}
