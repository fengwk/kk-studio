package ide

import (
	"context"
	"net/http"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/transport"
)

func TestServiceResolvesTrustedHeadersOnlyForManagedDocument(t *testing.T) {
	f := newExpiryFixture(t)
	opened, _ := f.openRoot()
	ctx := context.Background()
	request := testViewRequest(opened.GetViewId(), opened.GetBindingEpoch())
	request.Headers = http.Header{
		"x-kk-studio-management-token": {"browser"}, "x-Kk-Studio-Origin": {"browser"}, "X-KK-Studio-Other": {"browser"},
		"Range": {"bytes=1-2"},
	}
	origin, base := "http://[::1]:8080", "/ide-static/4.123.0"
	doc := transport.IDEDocumentRequest{ViewRequest: request, StudioOrigin: origin, StaticBase: base}
	doc.Path = "/?folder=work"
	up, err := f.service.ResolveIDEDocument(ctx, doc)
	if err != nil {
		t.Fatal(err)
	}
	defer up.Release()
	if len(up.Headers) != 4 || up.Headers.Get("Range") != "bytes=1-2" || up.Headers.Get("X-KK-Studio-Origin") != origin ||
		up.Headers.Get("X-KK-Studio-Static-Base") != base || up.Headers.Get(managementTokenHeader) != f.manager.Session().ManagementToken {
		t.Fatal("wrong trusted document header set")
	}
	for _, path := range []string{"/", "/resource"} {
		request.Path = path
		ordinary, err := f.service.ResolveView(ctx, request)
		if err != nil {
			t.Fatal(err)
		}
		ordinary.Release()
		if len(ordinary.Headers) != 1 || ordinary.Headers.Get("Range") != "bytes=1-2" {
			t.Fatal("ordinary requests must not forward Studio header values")
		}
	}
	stale := doc
	stale.BindingEpoch++
	if _, err := f.service.ResolveIDEDocument(ctx, stale); FailureCode(err) != "VIEW_GONE" {
		t.Fatalf("expected current binding check, got %v", err)
	}
}
