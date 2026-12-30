package coding

import (
	"bytes"
	"context"
	"image"
	"image/png"
	"math/rand"
	"os"
	"path/filepath"
	"strings"
	"testing"

	imagescaler "github.com/fengwk/kk-studio/environment/internal/coding/image"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// fs.read must apply the output budget after resizing while still bounding source bytes.
func TestReadImageLimitsAtProductionBoundary(t *testing.T) {
	const width, height = 2000, 1200
	raster := image.NewNRGBA(image.Rect(0, 0, width, height))
	rng := rand.New(rand.NewSource(1))
	for i := 0; i < len(raster.Pix); i += 4 {
		raster.Pix[i] = uint8(rng.Intn(256))
		raster.Pix[i+1] = uint8(rng.Intn(256))
		raster.Pix[i+2] = uint8(rng.Intn(256))
		raster.Pix[i+3] = 255
	}
	var encoded bytes.Buffer
	if err := png.Encode(&encoded, raster); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "large.png")
	if err := os.WriteFile(path, encoded.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}
	call := runtime.CapabilityCall{
		InvocationID:   "scaled-image",
		Arguments:      mustJSON(map[string]any{"path": path}),
		MaxOutputBytes: int64(encoded.Len()) - 1,
		ImageInputTier: runtime.ImageInputTierP720,
	}
	result, err := Provider{}.Capabilities()["fs.read"](context.Background(), call, runtime.CapabilityContext{})
	if err != nil || result.Error || len(result.Contents) != 1 {
		t.Fatalf("scaled image read failed: result=%#v err=%v", result, err)
	}
	content := result.Contents[0]
	if int64(len(content.Bytes)) > call.MaxOutputBytes || int64(len(content.Bytes)) >= int64(encoded.Len()) {
		t.Fatalf("scaled output is %d bytes for source %d and budget %d", len(content.Bytes), encoded.Len(), call.MaxOutputBytes)
	}

	oversizedPath := filepath.Join(t.TempDir(), "oversized.png")
	file, err := os.Create(oversizedPath)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := file.Write([]byte("\x89PNG\r\n\x1a\n")); err != nil {
		file.Close()
		t.Fatal(err)
	}
	if err := file.Truncate(32<<20 + 1); err != nil {
		file.Close()
		t.Fatal(err)
	}
	if err := file.Close(); err != nil {
		t.Fatal(err)
	}
	call.Arguments = mustJSON(map[string]any{"path": oversizedPath})
	result, err = Provider{}.Capabilities()["fs.read"](context.Background(), call, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "input byte limit") {
		t.Fatalf("oversized image input was not rejected: result=%#v err=%v", result, err)
	}
}

func TestReadImageReportsScalingFailures(t *testing.T) {
	var pngBytes bytes.Buffer
	if err := png.Encode(&pngBytes, image.NewNRGBA(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	for _, tc := range []struct {
		name          string
		ctx           context.Context
		data          []byte
		code, message string
	}{
		{"budget", context.Background(), pngBytes.Bytes(), "INVALID_ARGUMENT", "tool output size limit"},
		{"malformed", context.Background(), []byte("\x89PNG\r\n\x1a\n"), "INVALID_ARGUMENT", "cannot parse image"},
		{"cancelled", ctx, pngBytes.Bytes(), "CANCELLED", "Operation cancelled"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			call := runtime.CapabilityCall{InvocationID: "image", MaxOutputBytes: 1}
			result, err := readImage(tc.ctx, call, "image/png", imagescaler.P720, tc.data)
			if err != nil || !result.Error || !strings.Contains(string(result.Details), `"code":"`+tc.code+`"`) || !strings.Contains(result.Contents[0].Text, tc.message) {
				t.Fatalf("result=%#v err=%v", result, err)
			}
		})
	}
}

// ORIGINAL remains byte-for-byte, but its original bytes must fit the invocation budget.
func TestReadOriginalImageHonorsOutputBudget(t *testing.T) {
	var encoded bytes.Buffer
	if err := png.Encode(&encoded, image.NewNRGBA(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "original.png")
	if err := os.WriteFile(path, encoded.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}
	call := runtime.CapabilityCall{InvocationID: "original", Arguments: mustJSON(map[string]any{"path": path}), MaxOutputBytes: int64(encoded.Len()) - 1, ImageInputTier: runtime.ImageInputTierOriginal}
	result, err := Provider{}.Capabilities()["fs.read"](context.Background(), call, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "output size limit") {
		t.Fatalf("ORIGINAL exceeded output budget without rejection: result=%#v err=%v", result, err)
	}
}
