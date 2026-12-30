package main

import (
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
)

// The OCI runtime jvmos-runc: runc, except that in a container about to be made the java command is the launcher. The image is
// not changed: the launcher is mounted over the image's java, and beside it the directory with QEMU, the kernel and the root
// image; the container gets /dev/kvm. So start scripts and the rest of the image work as before, and what java they start in
// the end runs in a machine. Containers without a java (sidecars, the pod's own "pause") are left to runc as they are.
//
//	docker:      "runtimes": {"jvmos": {"path": "/opt/jvmos/current/jvmos-runc"}} in /etc/docker/daemon.json (container/docker-runtime.sh)
//	Kubernetes:  container/k8s/runtime.yaml; runtimeClassName: jvmos
//
// /etc/jvmos/runtime.json may hold {"runc": "/path/to/runc", "tap": true}. tap: containers that ask for JVMOS_NET=tap get it,
// which means the capability NET_ADMIN, over their pod's network only.
func runtimeMain(args []string) {
	var conf struct {
		Runc string `json:"runc"`
		Tap  bool   `json:"tap"`
	}
	if b, err := os.ReadFile("/etc/jvmos/runtime.json"); err == nil {
		if err := json.Unmarshal(b, &conf); err != nil {
			die("/etc/jvmos/runtime.json: %v", err)
		}
	}
	runc := conf.Runc
	if runc == "" {
		var err error
		if runc, err = exec.LookPath("runc"); err != nil {
			for _, p := range []string{"/usr/bin/runc", "/usr/local/sbin/runc", "/usr/sbin/runc", "/var/lib/rancher/k3s/data/current/bin/runc", "/var/lib/rancher/rke2/bin/runc"} {
				if _, err := os.Stat(p); err == nil {
					runc = p
					break
				}
			}
		}
	}
	if runc == "" {
		die("no runc found: name it in /etc/jvmos/runtime.json")
	}
	if bundle, making := bundleOf(args); making {
		if err := prepare(filepath.Join(bundle, "config.json"), bundle, conf.Tap); err != nil {
			report(args, err)
			die("%v", err)
		}
	}
	die("%s: %v", runc, syscall.Exec(runc, append([]string{"runc"}, args...), os.Environ()))
}

// The bundle directory if this command line of runc makes a container.
func bundleOf(args []string) (string, bool) {
	bundle, making := ".", false
	for i, a := range args {
		switch {
		case (a == "create" || a == "run") && !making:
			making = true
		case (a == "--bundle" || a == "-b") && i+1 < len(args):
			bundle = args[i+1]
		case strings.HasPrefix(a, "--bundle="):
			bundle = a[len("--bundle="):]
		}
	}
	return bundle, making
}

// containerd shows the user the last error in runc's log.
func report(args []string, err error) {
	for i, a := range args {
		if a == "--log" && i+1 < len(args) {
			if f, e := os.OpenFile(args[i+1], os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); e == nil {
				b, _ := json.Marshal(map[string]string{"level": "error", "msg": "jvmos: " + err.Error()})
				f.Write(append(b, '\n'))
				f.Close()
			}
		}
	}
}

type object = map[string]any

func list(o object, key string) []any { l, _ := o[key].([]any); return l }
func child(o object, key string) object {
	c, _ := o[key].(object)
	if c == nil {
		c = object{}
		o[key] = c
	}
	return c
}

func prepare(file, bundle string, tapAllowed bool) error {
	b, err := os.ReadFile(file)
	if err != nil {
		return err
	}
	d := json.NewDecoder(strings.NewReader(string(b)))
	d.UseNumber() // device numbers and limits stay as they are
	var spec object
	if err := d.Decode(&spec); err != nil {
		return err
	}
	notes := child(spec, "annotations")
	if notes["io.kubernetes.cri.container-type"] == "sandbox" || notes["io.kubernetes.cri-o.ContainerType"] == "sandbox" {
		return nil
	}
	root, _ := child(spec, "root")["path"].(string)
	if !filepath.IsAbs(root) {
		root = filepath.Join(bundle, root)
	}
	process := child(spec, "process")
	env := map[string]string{}
	for _, e := range list(process, "env") {
		if s, ok := e.(string); ok {
			k, v, _ := strings.Cut(s, "=")
			env[k] = v
		}
	}
	javas := findJava(root, env, list(process, "args"))
	if len(javas) == 0 {
		return nil
	}

	self, err := os.Executable()
	if err != nil {
		return err
	}
	if self, err = filepath.EvalSymlinks(self); err != nil {
		return err
	}
	dir := filepath.Dir(self)
	mounts := list(spec, "mounts")
	bind := func(from, to string) {
		mounts = append(mounts, object{"destination": to, "type": "bind", "source": from, "options": []any{"rbind", "ro", "nosuid", "nodev", "rprivate"}})
	}
	bind(dir, "/opt/jvmos")
	for _, j := range javas {
		bind(self, j)
	}
	if real, ok := inside(root, "/usr/local/bin"); ok { // for kubectl exec POD -- jvmos ...
		bind(self, real+"/jvmos")
	}
	spec["mounts"] = mounts

	devices := []string{"/dev/kvm"}
	if env["JVMOS_NET"] == "tap" {
		if !tapAllowed {
			return fmt.Errorf(`JVMOS_NET=tap is not allowed on this node ("tap": true in /etc/jvmos/runtime.json allows it)`)
		}
		devices = append(devices, "/dev/net/tun", "/dev/vhost-net")
		caps := child(process, "capabilities")
		for _, set := range []string{"bounding", "effective", "permitted", "inheritable", "ambient"} {
			if l := list(caps, set); !slices.Contains(l, any("CAP_NET_ADMIN")) {
				caps[set] = append(l, "CAP_NET_ADMIN")
			}
		}
	}
	linux := child(spec, "linux")
	resources := child(linux, "resources")
	for _, p := range devices {
		var st syscall.Stat_t
		if err := syscall.Stat(p, &st); err != nil {
			if p == "/dev/kvm" && env["JVMOS_ACCEL"] != "tcg" {
				return fmt.Errorf("this node has no /dev/kvm (%w): jvmos needs hardware virtualization", err)
			}
			continue
		}
		major, minor := int64(st.Rdev>>8&0xfff), int64(st.Rdev&0xff|st.Rdev>>12&0xfff00)
		have := slices.ContainsFunc(list(linux, "devices"), func(x any) bool { o, _ := x.(object); return o["path"] == p })
		if !have {
			linux["devices"] = append(list(linux, "devices"), object{"path": p, "type": "c", "major": major, "minor": minor, "fileMode": 0666, "uid": 0, "gid": 0})
		}
		resources["devices"] = append(list(resources, "devices"), object{"allow": true, "type": "c", "major": major, "minor": minor, "access": "rw"})
	}
	if b, err = json.Marshal(spec); err != nil {
		return err
	}
	st, err := os.Stat(file)
	if err != nil {
		return err
	}
	return os.WriteFile(file, b, st.Mode().Perm())
}

// The java commands of an image, as real paths inside it: the one the container starts, those of JAVA_HOME and the PATH, and
// where the usual images keep theirs (a start script may choose one of them later).
func findJava(root string, env map[string]string, args []any) []string {
	var found []string
	try := func(p string) {
		real, ok := inside(root, p)
		if !ok || slices.Contains(found, real) {
			return
		}
		if st, err := os.Stat(filepath.Join(root, real)); err == nil && st.Mode().IsRegular() && st.Mode()&0111 != 0 {
			found = append(found, real)
		}
	}
	if len(args) > 0 {
		if s, _ := args[0].(string); filepath.Base(s) == "java" && filepath.IsAbs(s) {
			try(s)
		}
	}
	if h := env["JAVA_HOME"]; h != "" {
		try(h + "/bin/java")
	}
	for _, d := range strings.Split(env["PATH"], ":") {
		if d != "" {
			try(d + "/java")
		}
	}
	for _, g := range []string{"/usr/bin/java", "/opt/java/openjdk/bin/java", "/opt/java/*/bin/java", "/usr/lib/jvm/*/bin/java", "/usr/java/*/bin/java", "/opt/*/bin/java", "/layers/*/*/bin/java"} {
		m, _ := filepath.Glob(filepath.Join(root, g))
		for _, p := range m {
			try(strings.TrimPrefix(p, filepath.Clean(root)))
		}
	}
	return found
}

// Follows the links of a path as a process in the container would: never out of root.
func inside(root, path string) (string, bool) {
	rest, at := strings.Split(filepath.Clean("/"+path), "/"), "/"
	for links := 0; len(rest) > 0; {
		part := rest[0]
		rest = rest[1:]
		switch part {
		case "", ".":
			continue
		case "..":
			at = filepath.Dir(at)
			continue
		}
		next := filepath.Join(at, part)
		st, err := os.Lstat(filepath.Join(root, next))
		if err != nil {
			return "", false
		}
		if st.Mode()&os.ModeSymlink == 0 {
			at = next
			continue
		}
		if links++; links > 40 {
			return "", false
		}
		to, err := os.Readlink(filepath.Join(root, next))
		if err != nil {
			return "", false
		}
		if filepath.IsAbs(to) {
			at = "/"
		}
		rest = append(strings.Split(to, "/"), rest...)
	}
	return at, true
}
