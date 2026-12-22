package localagent

import (
	"encoding/json"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

// Run with -benchtime=100000x. Bytes written includes JSON metadata bytes.
// Set TMPDIR to a directory on the target physical disk to measure durable I/O;
// b.TempDir uses TMPDIR, which may otherwise reside on tmpfs.
func BenchmarkJournalSave(b *testing.B) {
	for _, ack := range []bool{true, false} {
		name := "offline"
		if ack {
			name = "ack"
		}
		b.Run(name, func(b *testing.B) {
			s := &Service{dir: b.TempDir(), changed: make(chan struct{})}
			if err := native.EnsurePrivateDirectory(s.dir); err != nil {
				b.Fatal(err)
			}
			r := &localjournal.Record{Authorization: &p.LocalLaunchAuthorization{TurnId: "66666666-6666-4666-8666-666666666666", ExecutionId: "benchmark"}, Requests: map[string]localjournal.Receipt{}, Expires: time.Now().Add(time.Hour)}
			data := make([]byte, 1024)
			var written int64
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				r.Last++
				r.Events = append(r.Events, data)
				r.BodyBytes += len(data)
				for r.BodyBytes > bodyBudget {
					r.Trim(r.Floor + 1)
				}
				if !s.save("benchmark", r) {
					b.Fatal(s.failed)
				}
				metadata := *r
				metadata.Events = nil
				body, _ := json.Marshal(&metadata)
				written += int64(len(body) + len(data) + 16)
				if ack {
					r.Ack = r.Last
					r.Trim(r.Last)
				}
			}
			b.ReportMetric(float64(written)/float64(b.N), "write-B/frame")
		})
	}
}
