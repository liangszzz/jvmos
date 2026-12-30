package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
)

const inspectUsage = `usage: jvmos COMMAND          (kubectl exec POD -- jvmos COMMAND)
  info        memory, heap, garbage collections, connections
  metrics     the same in the format of Prometheus
  threads     what every thread does, virtual ones included
  histogram   the classes that fill the heap
  heapdump    a heap dump on standard output (it holds everything in memory, passwords too)
  gc          collect garbage
  stop        end the application as SIGTERM does
`

// Asks the running machine through its administration port. The launcher holds the address and the token in a file without a
// name; only its own user can look there.
func inspect(args []string) int {
	method, path := http.MethodGet, ""
	if len(args) == 1 {
		switch args[0] {
		case "info", "metrics", "threads", "histogram", "heapdump":
			path = args[0]
		case "gc":
			method, path = http.MethodPost, "gc"
		case "stop":
			method, path = http.MethodPost, "shutdown"
		}
	}
	if path == "" {
		fmt.Fprint(os.Stderr, inspectUsage)
		return 2
	}
	files, _ := filepath.Glob("/proc/[0-9]*/fd/*")
	for _, f := range files {
		if l, _ := os.Readlink(f); !strings.HasPrefix(l, "/memfd:jvmos-admin") {
			continue
		}
		where, token, ok := strings.Cut(readLine(f), " ")
		if !ok {
			continue
		}
		r, _ := http.NewRequest(method, "http://"+where+"/"+path, nil)
		r.Header.Set("Authorization", "Bearer "+token)
		a, err := (&http.Client{Transport: &http.Transport{}}).Do(r)
		if err != nil {
			say("the machine does not answer: %v", err)
			return 1
		}
		defer a.Body.Close()
		out := io.Writer(os.Stdout)
		if a.StatusCode != 200 {
			out = os.Stderr
		}
		if _, err := io.Copy(out, a.Body); err != nil || a.StatusCode != 200 {
			return 1
		}
		return 0
	}
	say("no jvmos machine runs in this container (or it belongs to another user)")
	return 1
}
