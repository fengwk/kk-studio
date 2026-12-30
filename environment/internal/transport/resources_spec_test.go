package transport

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/environment/internal/runtime"
	"google.golang.org/protobuf/proto"
)

const specInvocationID = "123e4567-e89b-12d3-a456-426614174000"

// Verifies a FAILED commit ends the transfer without another request or commit.
func TestUpload_FailedCommitIsTerminal(t *testing.T) {
	requestCount, commitCount := 0, 0
	control := uploadExchangeStub{
		request: func(_ context.Context, _ string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
			requestCount++
			ticket := uploadTicket(request.GetTransferId(), protocol.TicketState_TICKET_PENDING, testUploadID)
			ticket.PresignedPut = &protocol.PresignedPut{Method: proto.String(http.MethodPut), Url: proto.String("http://storage.example/upload"), ExpiresAtEpochMs: futureUploadExpiry()}
			return ticket, nil
		},
		commit: func(_ context.Context, _, transferID string, uploadID int64) (*protocol.ResourceUploadTicket, error) {
			commitCount++
			return uploadTicket(transferID, protocol.TicketState_TICKET_FAILED, 0), nil
		},
	}
	putCount := 0
	uploader := &ResourceUploader{
		Control: control,
		Network: uploadTestNetwork(func(*http.Request) (*http.Response, error) {
			putCount++
			return &http.Response{StatusCode: http.StatusNoContent, Body: io.NopCloser(strings.NewReader("")), Header: make(http.Header)}, nil
		}),
	}
	_, err := uploader.Upload(context.Background(), specInvocationID, uploadContent())
	var uploadErr *runtimeapi.ResourceUploadError
	if !errors.As(err, &uploadErr) || uploadErr.Stage != "commit" || uploadErr.Category != "ticket-failed" {
		t.Fatalf("commit error = %#v", err)
	}
	if putCount != 1 || requestCount != 1 || commitCount != 1 {
		t.Fatalf("request=%d commit=%d PUT=%d; want 1, 1, 1", requestCount, commitCount, putCount)
	}
}

// Verifies a failed ticket does not expose its message or presigned data.
func TestUpload_FailedTicketRedactsPresignedData(t *testing.T) {
	control := uploadExchangeStub{
		request: func(_ context.Context, _ string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
			return &protocol.ResourceUploadTicket{
				TransferId: proto.String(request.GetTransferId()),
				State:      protocol.TicketState_TICKET_FAILED,
				Message:    proto.String("https://storage.example/object?signature=secret"),
				PresignedPut: &protocol.PresignedPut{
					Method:  proto.String(http.MethodPut),
					Url:     proto.String("https://storage.example/object?signature=secret"),
					Headers: map[string]string{"Authorization": "private-header"},
				},
			}, nil
		},
		commit: func(context.Context, string, string, int64) (*protocol.ResourceUploadTicket, error) {
			t.Fatal("failed request ticket was committed")
			return nil, nil
		},
	}
	_, err := (&ResourceUploader{Control: control}).Upload(context.Background(), specInvocationID, uploadContent())
	if err == nil || strings.Contains(err.Error(), "storage.example") || strings.Contains(err.Error(), "secret") || strings.Contains(err.Error(), "private-header") {
		t.Fatalf("failed ticket error leaked presigned data: %v", err)
	}
}

// Verifies cancellation interrupts a ticket wait.
func TestUpload_AbortedTicketWait(t *testing.T) {
	started := make(chan struct{})
	control := uploadExchangeStub{
		request: func(ctx context.Context, _ string, _ *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
			close(started)
			<-ctx.Done()
			return nil, ctx.Err()
		},
		commit: func(context.Context, string, string, int64) (*protocol.ResourceUploadTicket, error) {
			t.Fatal("cancelled upload was committed")
			return nil, nil
		},
	}
	uploader := &ResourceUploader{Control: control}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		_, err := uploader.Upload(ctx, specInvocationID, uploadContent())
		done <- err
	}()
	<-started
	cancel()
	select {
	case err := <-done:
		var uploadErr *runtimeapi.ResourceUploadError
		if !errors.As(err, &uploadErr) || uploadErr.Category != "cancelled" || !uploadErr.CleanupConfirmed {
			t.Fatalf("cancelled upload error = %#v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("cancelled upload did not return")
	}
}

// Verifies an already-cancelled invocation fails without sending a request.
func TestUpload_AlreadyCancelledDoesNotRequestTicket(t *testing.T) {
	called := false
	control := uploadExchangeStub{
		request: func(context.Context, string, *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
			called = true
			return nil, errors.New("unexpected request")
		},
		commit: func(context.Context, string, string, int64) (*protocol.ResourceUploadTicket, error) {
			t.Fatal("cancelled upload was committed")
			return nil, nil
		},
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	_, err := (&ResourceUploader{Control: control}).Upload(ctx, specInvocationID, uploadContent())
	var uploadErr *runtimeapi.ResourceUploadError
	if !errors.As(err, &uploadErr) || uploadErr.Category != "cancelled" || !uploadErr.CleanupConfirmed {
		t.Fatalf("cancelled upload error = %#v", err)
	}
	if called {
		t.Fatal("cancelled invocation sent a control request")
	}
}

// Verifies a timed-out ticket request retries with the original transfer ID.
func TestUpload_TicketTimeoutRetriesTransfer(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var transferIDs []string
		requestCount := 0
		control := uploadExchangeStub{
			request: func(ctx context.Context, _ string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
				requestCount++
				transferIDs = append(transferIDs, request.GetTransferId())
				if requestCount == 1 {
					<-ctx.Done()
					return nil, ctx.Err()
				}
				return uploadTicket(request.GetTransferId(), protocol.TicketState_TICKET_READY, testUploadID), nil
			},
			commit: func(context.Context, string, string, int64) (*protocol.ResourceUploadTicket, error) {
				t.Fatal("READY request ticket needed no commit")
				return nil, nil
			},
		}
		uploader := &ResourceUploader{Control: control}
		started := time.Now()
		got, err := uploader.Upload(context.Background(), specInvocationID, uploadContent())
		if err != nil {
			t.Fatal(err)
		}
		if got.UploadID != testUploadID {
			t.Fatalf("upload ID = %d, want %d", got.UploadID, testUploadID)
		}
		if requestCount != 2 || len(transferIDs) != 2 || transferIDs[0] == "" || transferIDs[0] != transferIDs[1] {
			t.Fatalf("request count=%d transfer IDs=%v", requestCount, transferIDs)
		}
		if elapsed := time.Since(started); elapsed != uploadTicketWait+uploadBackoff {
			t.Fatalf("elapsed = %v, want %v", elapsed, uploadTicketWait+uploadBackoff)
		}
	})
}

// Verifies a pending commit is retried without repeating the PUT.
func TestUpload_PendingCommitRetriesWithoutPut(t *testing.T) {
	requestCount, commitCount, putCount := 0, 0, 0
	control := uploadExchangeStub{
		request: func(_ context.Context, _ string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
			requestCount++
			ticket := uploadTicket(request.GetTransferId(), protocol.TicketState_TICKET_PENDING, testUploadID)
			ticket.PresignedPut = &protocol.PresignedPut{Method: proto.String(http.MethodPut), Url: proto.String("http://storage.example/upload"), ExpiresAtEpochMs: futureUploadExpiry()}
			return ticket, nil
		},
		commit: func(_ context.Context, _, transferID string, uploadID int64) (*protocol.ResourceUploadTicket, error) {
			commitCount++
			state := protocol.TicketState_TICKET_PENDING
			if commitCount == 2 {
				state = protocol.TicketState_TICKET_READY
			}
			return uploadTicket(transferID, state, uploadID), nil
		},
	}
	uploader := &ResourceUploader{
		Control: control,
		Network: uploadTestNetwork(func(*http.Request) (*http.Response, error) {
			putCount++
			return &http.Response{StatusCode: http.StatusNoContent, Body: io.NopCloser(strings.NewReader("")), Header: make(http.Header)}, nil
		}),
	}
	if _, err := uploader.Upload(context.Background(), specInvocationID, uploadContent()); err != nil {
		t.Fatal(err)
	}
	if requestCount != 1 || commitCount != 2 || putCount != 1 {
		t.Fatalf("request=%d commit=%d PUT=%d; want 1, 2, 1", requestCount, commitCount, putCount)
	}
}
