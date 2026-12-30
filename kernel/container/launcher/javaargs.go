package main

import (
	"archive/zip"
	"bufio"
	"fmt"
	"io"
	"os"
	"strings"
)

// What a java command line asks for.
type javaCommand struct {
	options   []string // for the JVM, in order
	classPath string
	modPath   []string
	main      string // the main class
	args      []string
	info      string // -version and the like: nothing to run
	maxHeap   int64  // -Xmx in bytes, 0 if absent
	agents    bool   // a -javaagent is among the options
	unsafe    bool   // --add-modules jdk.unsupported
}

// the options whose value is the next argument
var withValue = map[string]bool{
	"--add-modules": true, "--add-exports": true, "--add-opens": true, "--add-reads": true, "--limit-modules": true,
	"--upgrade-module-path": true, "--patch-module": true, "--enable-native-access": true, "--illegal-native-access": true,
	"--finalization": true, "--sun-misc-unsafe-memory-access": true,
}

func parseJava(argv []string, env func(string) string) (*javaCommand, error) {
	argv, err := expand(argv)
	if err != nil {
		return nil, err
	}
	if o := env("JDK_JAVA_OPTIONS"); o != "" {
		pre, err := expand(tokens(o))
		if err != nil {
			return nil, err
		}
		argv = append(pre, argv...)
	}
	c := &javaCommand{classPath: env("CLASSPATH")}
	if c.classPath == "" {
		c.classPath = "."
	}
	jar, module := false, ""
	i := 0
	value := func() (string, error) {
		if i+1 >= len(argv) {
			return "", fmt.Errorf("%s needs a value", argv[i])
		}
		i++
		return argv[i], nil
	}
	for ; i < len(argv) && module == ""; i++ {
		a := argv[i]
		if !strings.HasPrefix(a, "-") {
			break
		}
		name, val, eq := a, "", false
		if strings.HasPrefix(a, "--") {
			name, val, eq = strings.Cut(a, "=")
		}
		switch {
		case a == "-jar":
			jar = true // the file is the first argument that is not an option; what follows it is the application's
		case a == "-cp", a == "-classpath", name == "--class-path":
			if !eq {
				if val, err = value(); err != nil {
					return nil, err
				}
			}
			c.classPath = val
		case a == "-p", name == "--module-path":
			if !eq {
				if val, err = value(); err != nil {
					return nil, err
				}
			}
			c.modPath = append(c.modPath, val)
		case a == "-m", name == "--module":
			if !eq {
				if val, err = value(); err != nil {
					return nil, err
				}
			}
			module = val
		case a == "-version", a == "--version", a == "-showversion", a == "--show-version", a == "-fullversion", a == "--full-version":
			if !strings.Contains(a, "show") {
				c.info = a
				return c, nil
			}
		case a == "-?", a == "-h", a == "-help", a == "--help", a == "-X", a == "--help-extra", a == "--list-modules", a == "-d",
			name == "--describe-module", a == "--validate-modules", a == "--dry-run", name == "--source":
			return nil, fmt.Errorf("%s is not something a jvmos machine can do", a)
		case withValue[name]:
			if !eq {
				if val, err = value(); err != nil {
					return nil, err
				}
			}
			c.options = append(c.options, name+"="+val)
			if name == "--add-modules" && strings.Contains(","+val+",", ",jdk.unsupported,") {
				c.unsafe = true
			}
		default:
			if strings.HasPrefix(a, "-Xmx") {
				c.maxHeap = size(a[4:])
			} else if strings.HasPrefix(a, "-XX:MaxHeapSize=") {
				c.maxHeap = size(a[16:])
			}
			if strings.HasPrefix(a, "-javaagent:") {
				c.agents = true
			}
			c.options = append(c.options, a)
		}
	}
	rest := argv[min(i, len(argv)):]
	switch {
	case jar && len(rest) > 0:
		jar := rest[0]
		rest = rest[1:]
		m, err := manifest(jar)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", jar, err)
		}
		if c.main = m["main-class"]; c.main == "" {
			return nil, fmt.Errorf("no main manifest attribute, in %s", jar)
		}
		c.classPath = jar
		for _, x := range strings.Fields(m["add-exports"]) {
			c.options = append(c.options, "--add-exports="+x+"=ALL-UNNAMED")
		}
		for _, x := range strings.Fields(m["add-opens"]) {
			c.options = append(c.options, "--add-opens="+x+"=ALL-UNNAMED")
		}
		if m["launcher-agent-class"] != "" {
			say("the jar's Launcher-Agent-Class is not started")
		}
	case module != "":
		mod, class, ok := strings.Cut(module, "/")
		if !ok {
			return nil, fmt.Errorf("-m %s: name the main class too (-m %s/CLASS)", mod, mod)
		}
		c.main = class
		c.options = append(c.options, "--add-modules="+mod)
		if dot := strings.LastIndexByte(class, '.'); dot > 0 {
			c.options = append(c.options, "--add-opens="+mod+"/"+class[:dot]+"=jvmos.kernel")
		}
	case len(rest) > 0:
		if c.main, rest = strings.ReplaceAll(rest[0], "/", "."), rest[1:]; strings.HasSuffix(c.main, ".java") {
			return nil, fmt.Errorf("source files cannot be run: compile them first")
		}
	default:
		return nil, fmt.Errorf("no main class, -jar or -m given")
	}
	c.args = rest
	return c, nil
}

// @file arguments, up to the main class; @@x is the argument @x.
func expand(argv []string) ([]string, error) {
	var out []string
	for i := 0; i < len(argv); i++ {
		a := argv[i]
		switch {
		case a == "--disable-@files":
			return append(out, argv[i+1:]...), nil
		case strings.HasPrefix(a, "@@"):
			out = append(out, a[1:])
		case strings.HasPrefix(a, "@") && len(a) > 1:
			b, err := os.ReadFile(a[1:])
			if err != nil {
				return nil, err
			}
			out = append(out, tokens(string(b))...)
		default:
			out = append(out, a)
			if a == "-cp" || a == "-classpath" || a == "--class-path" || a == "-p" || a == "--module-path" || withValue[a] {
				if i+1 < len(argv) {
					i++
					out = append(out, argv[i])
				}
			} else if a == "-jar" || a == "-m" || a == "--module" || strings.HasPrefix(a, "--module=") || !strings.HasPrefix(a, "-") {
				return append(out, argv[i+1:]...), nil // what follows is the application's
			}
		}
	}
	return out, nil
}

// The words of an argument file: quotes, escapes inside them, comments, a backslash that joins lines.
func tokens(s string) []string {
	var out []string
	var w strings.Builder
	in, quote := false, byte(0)
	flush := func() {
		if in {
			out = append(out, w.String())
			w.Reset()
			in = false
		}
	}
	for i := 0; i < len(s); i++ {
		ch := s[i]
		switch {
		case quote != 0 && ch == quote:
			quote = 0
		case quote != 0 && ch == '\\' && i+1 < len(s):
			i++
			switch s[i] {
			case 'n':
				w.WriteByte('\n')
			case 'r':
				w.WriteByte('\r')
			case 't':
				w.WriteByte('\t')
			case 'f':
				w.WriteByte('\f')
			case '\n', '\r': // the line goes on; its leading blanks do not count
				for i+1 < len(s) && strings.IndexByte(" \t\n\r\f", s[i+1]) >= 0 {
					i++
				}
			default:
				w.WriteByte(s[i])
			}
		case quote != 0:
			w.WriteByte(ch)
		case ch == '"' || ch == '\'':
			quote, in = ch, true
		case ch == '#' && !in:
			for i < len(s) && s[i] != '\n' {
				i++
			}
		case strings.IndexByte(" \t\n\r\f", ch) >= 0:
			flush()
		default:
			w.WriteByte(ch)
			in = true
		}
	}
	flush()
	return out
}

// One word of an argument file.
func quoted(s string) string {
	return `"` + strings.NewReplacer(`\`, `\\`, `"`, `\"`, "\n", `\n`, "\r", `\r`, "\t", `\t`, "\f", `\f`).Replace(s) + `"`
}

// 512m, 2g, 1048576; 0 if it is not a size
func size(s string) int64 {
	var n int64
	i := 0
	for ; i < len(s) && s[i] >= '0' && s[i] <= '9'; i++ {
		n = n*10 + int64(s[i]-'0')
	}
	if i == 0 || len(s) > i+1 {
		return 0
	}
	if i < len(s) {
		k := strings.IndexByte("kmgt", s[i]|0x20)
		if k < 0 {
			return 0
		}
		n <<= 10 * (k + 1)
	}
	return n
}

// The main attributes of a jar's manifest, by lower-case name.
func manifest(jar string) (map[string]string, error) {
	z, err := zip.OpenReader(jar)
	if err != nil {
		return nil, err
	}
	defer z.Close()
	m := map[string]string{}
	for _, f := range z.File {
		if !strings.EqualFold(f.Name, "META-INF/MANIFEST.MF") {
			continue
		}
		r, err := f.Open()
		if err != nil {
			return nil, err
		}
		defer r.Close()
		last := ""
		sc := bufio.NewScanner(io.LimitReader(r, 1<<20))
		for sc.Scan() {
			l := sc.Text()
			if l == "" {
				break // the main section ends
			}
			if l[0] == ' ' {
				m[last] += l[1:]
			} else if k, v, ok := strings.Cut(l, ":"); ok {
				last = strings.ToLower(k)
				m[last] = strings.TrimPrefix(v, " ")
			}
		}
		return m, sc.Err()
	}
	return m, nil
}
