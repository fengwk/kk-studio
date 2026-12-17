package update

import (
	"os"
	"path/filepath"
	"testing"
)

func TestManagedRollbackReleasesAdmissionOnlyAfterTerminalResult(t *testing.T) {
	const id = "f0d58434-5d26-4a89-837b-36cd4f51026a"
	root := t.TempDir()
	work := filepath.Join(root, ".work")
	if err := os.Mkdir(work, 0700); err != nil {
		t.Fatal(err)
	}
	write := func(path, text string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
	}
	write(filepath.Join(work, "managed-transaction"), "1|rolled-back|1.2.0|1.1.0|123|boot|"+id+"|1234\n")
	if !ManagedPending(root) {
		t.Fatal("rollback without terminal online observation admitted new work")
	}
	write(filepath.Join(root, "last-operation.json"), `{"operationId":"`+id+`","targetVersion":"1.2.0","type":"update","result":"failed","phase":"rollback-offline"}`)
	if ManagedPending(root) {
		t.Fatal("terminal rollback did not release admission")
	}
	receipt, ok := ManagedRollback(root)
	if !ok || receipt.Command.OperationID != id || receipt.Phase != PhaseFailed || receipt.Message != "managed update failed; previous daemon online was not confirmed" {
		t.Fatalf("unexpected rollback receipt: %+v, found %t", receipt, ok)
	}
}
