package main

import (
	"fmt"
	"io"
	"net"
	"strconv"
	"sync"
)

// In a tap network the machine has the container's address, and what listens in it is not on the container's loopback
// interface. Whoever connects there (kubectl port-forward, another container of the pod) is passed on.
type proxies struct {
	to   string
	mu   sync.Mutex
	open map[int][]net.Listener
}

func (p *proxies) set(open bool, port int) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, l := range p.open[port] {
		l.Close()
	}
	delete(p.open, port)
	if !open {
		return nil
	}
	l, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return err
	}
	p.open[port] = []net.Listener{l}
	p.serve(l, port)
	if l, err := net.Listen("tcp6", fmt.Sprintf("[::1]:%d", port)); err == nil { // where there is IPv6
		p.open[port] = append(p.open[port], l)
		p.serve(l, port)
	}
	return nil
}

func (p *proxies) serve(l net.Listener, port int) {
	go func() {
		for {
			a, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer a.Close()
				b, err := net.Dial("tcp4", net.JoinHostPort(p.to, strconv.Itoa(port)))
				if err != nil {
					return
				}
				defer b.Close()
				var both sync.WaitGroup
				both.Add(2)
				pass := func(to, from net.Conn) {
					defer both.Done()
					io.Copy(to, from)
					to.(*net.TCPConn).CloseWrite()
				}
				go pass(a, b)
				go pass(b, a)
				both.Wait()
			}()
		}
	}()
}
