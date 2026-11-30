package client

import "testing"

func TestMapCaptureCoords(t *testing.T) {
	tests := []struct {
		name               string
		x, y               int
		ox, oy, cw, ch     int
		pw, ph             int
		wantX, wantY       int
	}{
		{
			name: "primary unscaled",
			x:    500, y: 300,
			ox: 0, oy: 0, cw: 1920, ch: 1080, pw: 1920, ph: 1080,
			wantX: 500, wantY: 300,
		},
		{
			name: "secondary right monitor scaled",
			x:    683, y: 384,
			ox: 1920, oy: 0, cw: 1366, ch: 768, pw: 1920, ph: 1080,
			wantX: 2880, wantY: 540,
		},
		{
			name: "secondary left monitor negative origin",
			x:    100, y: 200,
			ox: -1920, oy: -100, cw: 1920, ch: 1080, pw: 1920, ph: 1080,
			wantX: -1820, wantY: 100,
		},
		{
			name: "all monitors combined virtual desktop",
			x:    960, y: 270,
			ox: -1920, oy: 0, cw: 1920, ch: 540, pw: 3840, ph: 1080,
			wantX: 0, wantY: 540,
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			gotX, gotY := MapCaptureCoords(tc.x, tc.y, tc.ox, tc.oy, tc.cw, tc.ch, tc.pw, tc.ph)
			if gotX != tc.wantX || gotY != tc.wantY {
				t.Fatalf("MapCaptureCoords(%d,%d) = (%d,%d), want (%d,%d)", tc.x, tc.y, gotX, gotY, tc.wantX, tc.wantY)
			}
		})
	}
}
