package main

import (
	"archive/tar"
	"bufio"
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"unsafe"
)

const guestAddress, guestGateway, guestDNS = "10.0.2.15", "10.0.2.2", "10.0.2.3" // QEMU's user network
const guestAddress6, guestGateway6, guestDNS6 = "fec0::15", "fec0::2", "fec0::3"

func launch(argv []string) int {
	cmd, err := parseJava(argv, os.Getenv)
	if err != nil {
		die("%v", err)
	}
	if cmd.info != "" {
		b, _ := os.ReadFile(filepath.Join(home(), "java-version"))
		if strings.HasPrefix(cmd.info, "--") {
			os.Stdout.Write(b)
		} else {
			os.Stderr.Write(b)
		}
		return 0
	}
	accel := os.Getenv("JVMOS_ACCEL")
	if accel == "" {
		accel = "kvm"
	}
	if accel == "kvm" {
		checkKVM()
	}
	memMiB, cpus := machineSize(cmd.maxHeap)

	var n *network
	switch mode := os.Getenv("JVMOS_NET"); mode {
	case "", "user":
		n = userNetwork()
	case "tap":
		if n, err = tapNetwork(); err != nil {
			die("JVMOS_NET=tap: %v", err)
		}
	default:
		die("JVMOS_NET=%s: user or tap", mode)
	}

	token := make([]byte, 24)
	rand.Read(token)
	secret := hex.EncodeToString(token)
	hash := sha256.Sum256([]byte(secret))
	admin := adminPort()

	boot := bootDisk(cmd, n, admin, hex.EncodeToString(hash[:]))
	keep := memfd("jvmos-admin", []byte(fmt.Sprintf("%s:%d %s\n", n.reach, admin, secret))) // for the jvmos command (inspect.go)
	defer keep.Close()

	m := &machine{net: n, admin: admin, verbose: os.Getenv("JVMOS_VERBOSE") == "1"}
	return m.run(accel, memMiB, cpus, boot)
}

func adminPort() int {
	if p, err := strconv.Atoi(os.Getenv("JVMOS_ADMIN_PORT")); err == nil && p > 0 && p < 65536 {
		return p
	}
	return 19900
}

func checkKVM() {
	f, err := os.OpenFile("/dev/kvm", os.O_RDWR, 0)
	switch {
	case err == nil:
		f.Close()
	case errors.Is(err, os.ErrNotExist):
		die("there is no /dev/kvm in this container. Docker: --device /dev/kvm. Kubernetes: a device plugin or runtimeClassName: jvmos (kernel/container/README.md). The host itself needs KVM; in a cloud that is nested virtualization or a bare-metal machine")
	case errors.Is(err, syscall.EACCES):
		die("no permission to use /dev/kvm: this user (%d) is not in the group that owns it. Docker: --group-add $(stat -c %%g /dev/kvm). Kubernetes: securityContext.supplementalGroups", os.Getuid())
	case errors.Is(err, syscall.EPERM):
		die("/dev/kvm is here, but the container was not given the device: a hostPath volume alone is not enough (kernel/container/README.md)")
	default:
		die("%v", err)
	}
}

// ---- what the machine is told at boot

func javaArguments(cmd *javaCommand, n *network, admin int, tokenHash string) []string {
	mods := readLine(home() + "/java-modules") // java/modules.sh: JV_MODS
	if os.Getenv("JVMOS_UNSAFE") == "1" || cmd.unsafe {
		mods += ",jdk.unsupported"
	}
	a := append([]string{"-Xshare:auto"}, strings.Fields(readLine(home()+"/java-flags"))...) // java/modules.sh: JV_JVMFLAGS
	a = append(a,
		"-XX:+ErrorFileToStderr", // a crash report belongs into the container's log
		"--module-path="+strings.Join(append([]string{"/jvmos/mods"}, cmd.modPath...), ":"),
		"--add-modules="+mods,
		"--enable-native-access=jvmos.kernel,ALL-UNNAMED", "--illegal-native-access=deny",
		"-Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider", "-Djvmos.apps=/none", "-Djvmos.container=true",
		"-Djvmos.hosts=/etc/hosts", "-Djvmos.main="+cmd.main,
		"-Djvmos.admin.port="+strconv.Itoa(admin), "-Djvmos.admin.token.sha256="+tokenHash, "-Djvmos.admin.heapdump=true")
	a = append(a, n.properties()...)
	if cmd.agents { // other agents open sockets before main: the network has to be up first
		a = append(a, "-javaagent:/jvmos/jvmos-net.jar")
	}
	if certs := filepath.Join(os.Getenv("JAVA_HOME"), "lib/security/cacerts"); os.Getenv("JAVA_HOME") != "" {
		if _, err := os.Stat(certs); err == nil { // the image's own certificates, which may have been added to
			a = append(a, "-Djavax.net.ssl.trustStore="+certs)
		}
	}
	a = append(a, cmd.options...)
	a = append(a, "-cp", cmd.classPath, "-m", "jvmos.kernel/jvmos.kernel.Kernel")
	return append(a, cmd.args...)
}

// The archive the kernel unpacks into /.jvmos before it starts Java. It is kept in memory: it holds the environment.
func bootDisk(cmd *javaCommand, n *network, admin int, tokenHash string) *os.File {
	var conf, env bytes.Buffer
	for _, a := range javaArguments(cmd, n, admin, tokenHash) {
		conf.WriteString(quoted(a) + "\n")
	}
	for _, e := range os.Environ() {
		k, v, _ := strings.Cut(e, "=")
		if k == "JDK_JAVA_OPTIONS" {
			continue // already among the arguments
		}
		if k == "JAVA_TOOL_OPTIONS" && strings.Contains(v, "-javaagent:") {
			e = k + "=-javaagent:/jvmos/jvmos-net.jar " + v
		}
		env.WriteString(e + "\x00")
	}
	cwd, err := os.Getwd()
	if err != nil {
		cwd = "/"
	}
	host, _ := os.Hostname()
	var out bytes.Buffer
	t := tar.NewWriter(&out)
	for _, f := range []struct{ name, data string }{{"jvmos.conf", conf.String()}, {"env", env.String()}, {"cwd", cwd}, {"hostname", host}} {
		t.WriteHeader(&tar.Header{Name: f.name, Mode: 0444, Size: int64(len(f.data)), Format: tar.FormatUSTAR})
		io.WriteString(t, f.data)
	}
	t.Close()
	out.Write(make([]byte, (mib-out.Len()%mib)%mib))
	w := memfd("jvmos-boot", out.Bytes())
	defer w.Close()
	r, err := os.Open(fmt.Sprintf("/proc/self/fd/%d", w.Fd())) // QEMU asks for a descriptor that can only be read
	if err != nil {
		die("%v", err)
	}
	return r
}

func memfd(name string, data []byte) *os.File {
	b, _ := syscall.BytePtrFromString(name)
	fd, _, e := syscall.Syscall(sysMemfdCreate, uintptr(unsafe.Pointer(b)), 1 /* MFD_CLOEXEC */, 0)
	if e != 0 {
		die("memfd_create: %v", e)
	}
	f := os.NewFile(fd, name)
	if _, err := f.Write(data); err != nil {
		die("memfd: %v", err)
	}
	return f
}

// ---- the machine

type machine struct {
	net     *network
	admin   int
	verbose bool
	console net.Conn // the kernel's serial port
	qmp     *qmp
	mu      sync.Mutex
	exit    int      // what the kernel said, -1: nothing yet
	recent  []string // its last lines
}

func socketpair() (net.Conn, *os.File) {
	p, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM|syscall.SOCK_CLOEXEC, 0)
	if err != nil {
		die("socketpair: %v", err)
	}
	f := os.NewFile(uintptr(p[0]), "ours")
	c, err := net.FileConn(f)
	if err != nil {
		die("socketpair: %v", err)
	}
	f.Close()
	return c, os.NewFile(uintptr(p[1]), "theirs")
}

func (m *machine) run(accel string, memMiB int64, cpus int, boot *os.File) int {
	h := home()
	console, consoleQ := socketpair()
	control, controlQ := socketpair()
	outR, outW, err := os.Pipe()
	if err != nil {
		die("%v", err)
	}
	errR, errW, err := os.Pipe()
	if err != nil {
		die("%v", err)
	}
	m.console, m.exit = console, -1

	opts := fmt.Sprintf("jv.ncpu=%d jv.javadev=net jv.uid=%d jv.gid=%d", cpus, os.Getuid(), os.Getgid())
	if isMount("/tmp") {
		opts += " jv.tmp=host"
	}
	opts += m.net.six.kernelArgument()
	if x := os.Getenv("JVMOS_KERNEL_ARGS"); x != "" {
		opts += " " + x
	}
	devices := "pit=off,pic=off,rtc=off,isa-serial=on,ioapic2=off"
	speed := []string{"-enable-kvm", "-cpu", "host"}
	if accel != "kvm" { // to try things out where there is no KVM: slow, and the JVM may crash (kernel/README.md)
		say("software emulation, not KVM: for trying things out only")
		devices = "pit=on,pic=off,rtc=on,isa-serial=on,ioapic2=off"
		speed = []string{"-accel", "tcg,thread=single", "-cpu", "max"}
	}
	args := []string{"--library-path", h + "/qemu/lib", "--preload", h + "/qemu/lib/backlog.so", h + "/qemu/qemu-system-x86_64", "-L", h + "/qemu/share",
		"-machine", "microvm,acpi=off," + devices}
	args = append(args, speed...)
	args = append(args, "-smp", strconv.Itoa(cpus), "-m", strconv.FormatInt(memMiB, 10)+"M",
		"-nodefaults", "-no-user-config", "-nographic", "-no-reboot",
		"-sandbox", "on,obsolete=deny,elevateprivileges=deny,spawn=deny,resourcecontrol=deny",
		"-kernel", h+"/jvmos.elf",
		"-append", opts+" -- /lib64/ld-linux-x86-64.so.2 /jre/bin/java @/.jvmos/jvmos.conf",
		"-chardev", "socket,id=kernel,fd=3", "-serial", "chardev:kernel",
		"-chardev", "socket,id=control,fd=4", "-mon", "chardev=control,mode=control",
		"-add-fd", "fd=5,set=1", "-chardev", "file,id=out,path=/dev/fdset/1,append=on", "-device", "virtio-serial-device,id=vs0", "-device", "virtconsole,bus=vs0.0,chardev=out",
		"-add-fd", "fd=6,set=2", "-chardev", "file,id=err,path=/dev/fdset/2,append=on", "-device", "virtio-serial-device,id=vs1", "-device", "virtconsole,bus=vs1.0,chardev=err",
		"-drive", "id=root,file="+h+"/root.ext4,format=raw,if=none,readonly=on,file.locking=off", "-device", "virtio-blk-device,drive=root",
		"-add-fd", "fd=7,set=3", "-drive", "id=boot,file=/dev/fdset/3,format=raw,if=none,readonly=on,file.locking=off", "-device", "virtio-blk-device,drive=boot",
		"-fsdev", "local,id=box,path=/,security_model=none,multidevs=remap", "-device", "virtio-9p-device,fsdev=box,mount_tag=box",
		"-device", "virtio-balloon-device,free-page-reporting=on",
		"-device", "isa-debug-exit,iobase=0xf4,iosize=4")
	files := []*os.File{consoleQ, controlQ, outW, errW, boot}
	args = append(args, m.net.qemu(3+len(files))...)
	files = append(files, m.net.files...)

	q := exec.Command(h+"/qemu/ld.so", args...)
	q.ExtraFiles = files
	var complaints bytes.Buffer
	q.Stderr = &complaints
	q.Env = []string{"PATH=/usr/bin:/bin", "TMPDIR=/tmp", "QEMU_MODULE_DIR=" + h + "/qemu/modules"}
	q.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	signals := make(chan os.Signal, 8)
	signal.Notify(signals, syscall.SIGTERM, syscall.SIGINT, syscall.SIGQUIT, syscall.SIGHUP)
	if err := q.Start(); err != nil {
		die("cannot start the emulator: %v", err)
	}
	for _, f := range files {
		f.Close()
	}
	m.qmp = newQMP(control)

	var pumps sync.WaitGroup
	pumps.Add(3)
	go func() { defer pumps.Done(); io.Copy(os.Stdout, outR) }()
	go func() { defer pumps.Done(); io.Copy(os.Stderr, errR) }()
	go func() { defer pumps.Done(); m.listen() }()
	go func() {
		for s := range signals {
			if s == syscall.SIGQUIT {
				m.console.Write([]byte{0x1c})
			} else {
				m.console.Write([]byte{3}) // the application gets SIGTERM; a second one stops the machine at once
			}
		}
	}()
	err = q.Wait()
	pumps.Wait()

	m.mu.Lock()
	defer m.mu.Unlock()
	if m.exit >= 0 {
		return m.exit
	}
	// The machine did not end by itself.
	if ws, ok := q.ProcessState.Sys().(syscall.WaitStatus); ok && ws.Signaled() {
		say("the emulator was killed: %v", ws.Signal())
		m.last()
		return 128 + int(ws.Signal())
	}
	say("the machine failed (%v)", err)
	os.Stderr.Write(complaints.Bytes())
	m.last()
	return 1
}

func (m *machine) last() {
	if !m.verbose {
		for _, l := range m.recent {
			fmt.Fprintln(os.Stderr, l)
		}
	}
}

// What the kernel says on its console: the ports the application opens, and how it ended.
func (m *machine) listen() {
	sc := bufio.NewScanner(m.console)
	sc.Buffer(make([]byte, 4096), mib)
	for sc.Scan() {
		l := strings.TrimRight(sc.Text(), "\r")
		if m.verbose {
			fmt.Fprintln(os.Stderr, l)
		}
		m.mu.Lock()
		if m.recent = append(m.recent, l); len(m.recent) > 60 {
			m.recent = m.recent[1:]
		}
		var sig, thread int
		if s, ok := strings.CutPrefix(l, "jvmos: exit "); ok {
			if c, err := strconv.Atoi(s); err == nil {
				m.exit = c & 255
			}
		} else if k, _ := fmt.Sscanf(l, "jvmos: thread %d killed by signal %d", &thread, &sig); k == 2 {
			m.exit = 128 + sig
		}
		m.mu.Unlock()
		if w := strings.Fields(l); len(w) == 4 && w[0] == "jvmos-port:" {
			if port, err := strconv.Atoi(w[3]); err == nil {
				if err := m.net.port(m.qmp, w[1] == "open", w[2], port); err != nil {
					say("port %d/%s cannot be reached from outside: %v", port, w[2], err)
				}
			}
		} else if !m.verbose && (strings.HasPrefix(l, "[jvmos] frame dropped") || strings.Contains(l, " denied: ") || strings.HasPrefix(l, "[jvmos] packet loop: ")) {
			fmt.Fprintln(os.Stderr, l)
		}
	}
}

func isMount(dir string) bool {
	for _, l := range strings.Split(readLine("/proc/self/mountinfo"), "\n") {
		if w := strings.Fields(l); len(w) > 4 && w[4] == dir {
			return true
		}
	}
	return false
}

// ---- QEMU's control channel

type qmp struct {
	mu sync.Mutex
	c  net.Conn
	in *bufio.Reader
	up bool
}

func newQMP(c net.Conn) *qmp { return &qmp{c: c, in: bufio.NewReader(c)} }

// One command; returns its result. Events are passed over.
func (q *qmp) call(command string, arguments any) (json.RawMessage, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if !q.up {
		if _, err := q.in.ReadBytes('\n'); err != nil { // the greeting
			return nil, err
		}
		q.up = true
		if _, err := q.one("qmp_capabilities", nil); err != nil {
			return nil, err
		}
	}
	return q.one(command, arguments)
}
func (q *qmp) one(command string, arguments any) (json.RawMessage, error) {
	m := map[string]any{"execute": command}
	if arguments != nil {
		m["arguments"] = arguments
	}
	b, _ := json.Marshal(m)
	if _, err := q.c.Write(append(b, '\n')); err != nil {
		return nil, err
	}
	for {
		l, err := q.in.ReadBytes('\n')
		if err != nil {
			return nil, err
		}
		var r struct {
			Return json.RawMessage `json:"return"`
			Error  *struct {
				Desc string `json:"desc"`
			} `json:"error"`
		}
		if json.Unmarshal(l, &r) != nil {
			continue
		}
		if r.Error != nil {
			return nil, errors.New(r.Error.Desc)
		}
		if r.Return != nil {
			return r.Return, nil
		}
	}
}

// A command of QEMU's human monitor: silence is success.
func (q *qmp) monitor(line string) error {
	r, err := q.call("human-monitor-command", map[string]string{"command-line": line})
	if err != nil {
		return err
	}
	var s string
	if json.Unmarshal(r, &s); strings.TrimSpace(s) != "" {
		return errors.New(strings.TrimSpace(s))
	}
	return nil
}
