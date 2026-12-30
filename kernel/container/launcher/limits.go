package main

import (
	"math"
	"os"
	"path"
	"runtime"
	"strconv"
	"strings"
)

func readLine(f string) string {
	b, _ := os.ReadFile(f)
	return strings.TrimSpace(string(b))
}

// The files of a cgroup controller, from the container's own group up to the root of what it can see.
func cgroupFiles(controller, v1, v2 string) []string {
	var files []string
	for _, l := range strings.Split(readLine("/proc/self/cgroup"), "\n") {
		p := strings.SplitN(l, ":", 3)
		if len(p) != 3 {
			continue
		}
		root, name := "", ""
		if p[0] == "0" && p[1] == "" {
			root, name = "/sys/fs/cgroup", v2
		} else if strings.Contains(","+p[1]+",", ","+controller+",") {
			root, name = "/sys/fs/cgroup/"+controller, v1
		} else {
			continue
		}
		for d := path.Clean("/" + p[2]); ; d = path.Dir(d) {
			files = append(files, path.Join(root, d, name))
			if d == "/" {
				break
			}
		}
	}
	return files
}

// The memory limit of the container in bytes, 0 if it has none.
func memoryLimit() int64 {
	limit := int64(0)
	for _, f := range cgroupFiles("memory", "memory.limit_in_bytes", "memory.max") {
		if n, err := strconv.ParseInt(readLine(f), 10, 64); err == nil && n < math.MaxInt64/2 && (limit == 0 || n < limit) {
			limit = n
		}
	}
	if limit >= hostMemory() {
		return 0
	}
	return limit
}

// How many CPUs' worth of time the container may use, 0 if it is not limited.
func cpuLimit() float64 {
	limit := 0.0
	use := func(quota, period string) {
		q, e1 := strconv.ParseFloat(quota, 64)
		p, e2 := strconv.ParseFloat(period, 64)
		if e1 == nil && e2 == nil && q > 0 && p > 0 && (limit == 0 || q/p < limit) {
			limit = q / p
		}
	}
	for _, f := range cgroupFiles("cpu", "cpu.cfs_quota_us", "cpu.max") {
		if strings.HasSuffix(f, "cpu.max") {
			if w := strings.Fields(readLine(f)); len(w) == 2 {
				use(w[0], w[1])
			}
		} else {
			use(readLine(f), readLine(path.Join(path.Dir(f), "cpu.cfs_period_us")))
		}
	}
	return limit
}

func hostMemory() int64 {
	for _, l := range strings.Split(readLine("/proc/meminfo"), "\n") {
		if w := strings.Fields(l); len(w) >= 2 && w[0] == "MemTotal:" {
			n, _ := strconv.ParseInt(w[1], 10, 64)
			return n << 10
		}
	}
	return 0
}

const (
	mib = 1 << 20
	// What the container needs beside the machine's memory: QEMU, its page tables, the launcher (container/README.md says how measured).
	overheadMiB = 96
	minGuestMiB = 256
	maxCPUs     = 32 // of the kernel
	freeCPUs    = 8  // used when nothing limits the container
)

// The size of the machine: what the container may use, less what goes to the emulator. An ordinary JVM sizes its heap by the
// container's limit; this one by the machine's memory, so the usual options (-Xmx, -XX:MaxRAMPercentage) mean the same.
func machineSize(maxHeap int64) (memMiB int64, cpus int) {
	cpus = min(runtime.NumCPU(), freeCPUs)
	if l := cpuLimit(); l > 0 {
		cpus = min(int(math.Ceil(l)), runtime.NumCPU(), maxCPUs)
	}
	if n, err := strconv.Atoi(os.Getenv("JVMOS_CPUS")); err == nil && n > 0 {
		cpus = min(n, maxCPUs)
	}
	limit := memoryLimit()
	switch n := size(os.Getenv("JVMOS_MEMORY")); {
	case n > 0:
		memMiB = n / mib
	case limit > 0:
		memMiB = limit/mib - overheadMiB
	default:
		memMiB = max(1024, maxHeap/mib+512)
	}
	if memMiB < minGuestMiB {
		die("the memory limit of %d MiB is too small: the machine needs %d MiB and the emulator around it %d MiB", limit/mib, minGuestMiB, overheadMiB)
	}
	if maxHeap/mib >= memMiB {
		say("-Xmx is %d MiB, but the machine has only %d MiB: the application will run out of memory before its heap is full", maxHeap/mib, memMiB)
	}
	return memMiB, max(cpus, 1)
}
