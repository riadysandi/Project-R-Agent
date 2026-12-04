package main

import (
	"encoding/base64"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unsafe"
)

var procCryptProtectData = modCrypt32.NewProc("CryptProtectData")

func TestDecryptDPAPIIfNeeded(t *testing.T) {
	if got := decryptDPAPIIfNeeded("PR-AGT-PLAIN123"); got != "PR-AGT-PLAIN123" {
		t.Fatalf("expected plaintext passthrough, got %q", got)
	}

	secret := "PR-AGT-SECRET-XYZ"
	inBlob := newDataBlob([]byte(secret))
	entropyBlob := newDataBlob(dpapiEntropy)
	var outBlob dataBlob

	// CRYPTPROTECT_LOCAL_MACHINE (0x4) | CRYPTPROTECT_UI_FORBIDDEN (0x1)
	r, _, err := procCryptProtectData.Call(
		uintptr(unsafe.Pointer(inBlob)),
		0,
		uintptr(unsafe.Pointer(entropyBlob)),
		0,
		0,
		0x05,
		uintptr(unsafe.Pointer(&outBlob)),
	)
	if r == 0 || outBlob.pbData == nil {
		t.Fatalf("CryptProtectData failed: %v", err)
	}
	defer procLocalFree.Call(uintptr(unsafe.Pointer(outBlob.pbData)))

	cipherBytes := unsafe.Slice(outBlob.pbData, outBlob.cbData)
	encoded := dpapiPrefix + base64.StdEncoding.EncodeToString(cipherBytes)

	if got := decryptDPAPIIfNeeded(encoded); got != secret {
		t.Fatalf("expected %q, got %q", secret, got)
	}

	if got := decryptDPAPIIfNeeded("dpapi:not-valid-base64!!!"); got != "" {
		t.Fatalf("expected empty string on invalid dpapi payload, got %q", got)
	}
}

func TestRotatingLogWriter(t *testing.T) {
	dir := t.TempDir()
	logPath := filepath.Join(dir, "remote.log")
	w := &rotatingLogWriter{path: logPath, maxBytes: 32}

	if _, err := w.Write([]byte(strings.Repeat("A", 40) + "\n")); err != nil {
		t.Fatalf("first write failed: %v", err)
	}
	if _, err := w.Write([]byte("second-line\n")); err != nil {
		t.Fatalf("second write failed: %v", err)
	}

	backupPath := filepath.Join(dir, "remote.1.log")
	b1, err := os.ReadFile(backupPath)
	if err != nil {
		t.Fatalf("expected rotated backup file: %v", err)
	}
	if !strings.Contains(string(b1), "AAAA") {
		t.Fatalf("unexpected backup contents: %q", string(b1))
	}

	b2, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatalf("expected active log file: %v", err)
	}
	if string(b2) != "second-line\n" {
		t.Fatalf("unexpected active log contents: %q", string(b2))
	}
}
