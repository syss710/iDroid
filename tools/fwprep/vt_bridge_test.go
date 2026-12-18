// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"testing"
)

func TestScreenAdapterPatch(t *testing.T) {
	old := activePatches
	activePatches = codePatches
	defer func() { activePatches = old }()

	// Synthetic executable subcache header, no firmware content.
	b := make([]byte, 0x4000)
	le.PutUint32(b[0x10:], 0x238)
	le.PutUint32(b[0x14:], 1)
	le.PutUint64(b[0x238:], screenAdapterAddress-0x1000)
	le.PutUint64(b[0x240:], uint64(len(b)))
	le.PutUint32(b[0x254:], 5)
	b[0xfff], b[0x2000] = 1, 2
	check := func() {
		t.Helper()
		if n, err := applyCodePatches(b); err != nil || n != 1 {
			t.Fatalf("patched %d locations: %v", n, err)
		}
		if b[0xfff] != 1 || b[0x2000] != 2 {
			t.Fatal("adapter changed bytes outside reserved space")
		}
		for i, word := range screenAdapterWords() {
			if le.Uint32(b[0x1000+4*i:]) != word {
				t.Fatalf("unexpected adapter word %d", i)
			}
		}
	}
	check()
	check()

	b[0x1fff] = 1
	before := bytes.Clone(b)
	if _, err := applyCodePatches(b); err == nil || !bytes.Equal(b, before) {
		t.Fatal("unknown adapter contents were not rejected cleanly")
	}
}

func TestScreenAdapterCompleteFramesUpgrade(t *testing.T) {
	old := activePatches
	activePatches = codePatches
	defer func() { activePatches = old }()

	// A narrow synthetic mapping containing only the old iDroid caller.
	const base = 0x197471A70
	const off = 0x400
	b := make([]byte, off+20)
	le.PutUint32(b[0x10:], 0x238)
	le.PutUint32(b[0x14:], 1)
	le.PutUint64(b[0x238:], base)
	le.PutUint64(b[0x240:], 20)
	le.PutUint64(b[0x248:], off)
	le.PutUint32(b[0x254:], 5)
	for i, w := range []uint32{0x35000440, 0xAA1703E0, 0x910183E1, 0x9432B189, 0x1400001F} {
		le.PutUint32(b[off+4*i:], w)
	}
	before := bytes.Clone(b)
	b[off+19] ^= 1
	if _, err := applyCodePatches(b); err == nil {
		t.Fatal("accepted modified caller")
	}
	copy(b, before)
	for range 2 {
		if n, err := applyCodePatches(b); err != nil || n != 1 {
			t.Fatalf("patched %d locations: %v", n, err)
		}
		// CBNZ W0 to error cleanup, then B to success cleanup.
		if le.Uint32(b[off:]) != 0x35000440 || le.Uint32(b[off+4:]) != 0x14000022 {
			t.Fatal("screen source ownership paths changed")
		}
	}
}
