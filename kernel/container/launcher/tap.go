package main

import "errors"

type tap struct{}

func tapNetwork() (*network, error)        { return nil, errors.New("not yet") }
func (t *tap) properties() []string        { return nil }
func (t *tap) qemu(fd, files int) []string { return nil }
func (t *tap) remove()                     {}
