package main

import (
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func none(string) string { return "" }

func TestJavaCommand(t *testing.T) {
	f := filepath.Join(t.TempDir(), "args")
	os.WriteFile(f, []byte("-Xmx2g # a comment\n-cp \"/a b:/c\\\\d\" '-Dq=it is'\n"), 0600)
	for _, x := range []struct {
		line string
		want javaCommand
	}{
		{"-cp|/app|-Xms1m|Main|-cp|x", javaCommand{options: []string{"-Xms1m"}, classPath: "/app", main: "Main", args: []string{"-cp", "x"}}},
		{"--add-opens|java.base/java.lang=ALL-UNNAMED|--class-path=/x|p/Main", javaCommand{options: []string{"--add-opens=java.base/java.lang=ALL-UNNAMED"}, classPath: "/x", main: "p.Main", args: []string{}}},
		{"-p|/mods|-m|m/p.Main|@x", javaCommand{options: []string{"--add-modules=m", "--add-opens=m/p=jvmos.kernel"}, classPath: ".", modPath: []string{"/mods"}, main: "p.Main", args: []string{"@x"}}},
		{"@" + f + "|Main", javaCommand{options: []string{"-Xmx2g", "-Dq=it is"}, classPath: "/a b:/c\\d", main: "Main", args: []string{}, maxHeap: 2 << 30}},
		{"-version", javaCommand{classPath: ".", info: "-version"}},
	} {
		got, err := parseJava(strings.Split(x.line, "|"), none)
		if err != nil {
			t.Errorf("%s: %v", x.line, err)
		} else if !reflect.DeepEqual(*got, x.want) {
			t.Errorf("%s:\n got %#v\nwant %#v", x.line, *got, x.want)
		}
	}
	for _, bad := range []string{"", "-jar", "-jar|/none.jar", "-m|m", "Main.java", "--list-modules"} {
		if c, err := parseJava(strings.Split(bad, "|"), none); err == nil && bad != "" {
			t.Errorf("%q was accepted: %#v", bad, c)
		}
	}
}

func TestQuotedIsReadBack(t *testing.T) {
	want := []string{"a b", `"`, `\`, "two\nlines\t", "", "#x", "'", "ä"}
	var s strings.Builder
	for _, w := range want {
		s.WriteString(quoted(w) + "\n")
	}
	if got := tokens(s.String()); !reflect.DeepEqual(got, want) {
		t.Errorf("got %q", got)
	}
}

func TestSize(t *testing.T) {
	for s, want := range map[string]int64{"512m": 512 << 20, "2G": 2 << 30, "1048576": 1 << 20, "": 0, "m": 0, "1mb": 0} {
		if got := size(s); got != want {
			t.Errorf("%q: %d, wanted %d", s, got, want)
		}
	}
}

func TestLinksStayInside(t *testing.T) {
	r := t.TempDir()
	os.MkdirAll(r+"/usr/lib/jvm/x/bin", 0755)
	os.MkdirAll(r+"/usr/bin", 0755)
	os.WriteFile(r+"/usr/lib/jvm/x/bin/java", nil, 0755)
	os.Symlink("/usr/lib/jvm/x/bin/java", r+"/usr/bin/java")
	os.Symlink("../../../../../../../../../../usr/lib", r+"/out")
	os.Symlink("loop", r+"/loop")
	if p, ok := inside(r, "/usr/bin/java"); !ok || p != "/usr/lib/jvm/x/bin/java" {
		t.Error(p, ok)
	}
	if p, ok := inside(r, "/out/jvm"); !ok || p != "/usr/lib/jvm" {
		t.Error(p, ok)
	}
	if _, ok := inside(r, "/loop"); ok {
		t.Error("a loop has an end")
	}
	if got := findJava(r, map[string]string{"PATH": "/usr/bin"}, nil); !reflect.DeepEqual(got, []string{"/usr/lib/jvm/x/bin/java"}) {
		t.Error(got)
	}
}
