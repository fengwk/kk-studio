package protocol

import "strings"

func validateTempPublication(p *TempPublication) error {
	if err := uuid(p.RequestId, "tempPublication.requestId"); err != nil {
		return err
	}
	if err := uuid(p.OperationId, "tempPublication.operationId"); err != nil {
		return err
	}
	if err := uuid(p.ManagedEntryId, "tempPublication.managedEntryId"); err != nil {
		return err
	}
	if p.SizeBytes == nil || p.GetSizeBytes() < 0 || p.GetSizeBytes() > 2<<30 || p.ExpiresAtMs <= 0 {
		return invalid("invalid tempPublication size or expiry")
	}
	if strings.TrimSpace(p.Filename) == "" || len(p.Filename) > 240 || strings.ContainsRune(p.Filename, 0) ||
		p.RelativePath == "" || len(p.RelativePath) > 512 || strings.ContainsRune(p.RelativePath, 0) {
		return invalid("invalid tempPublication filename or path")
	}
	if err := mediaType(p.MediaType, "tempPublication.mediaType"); err != nil {
		return err
	}
	return sha(p.Sha256, "tempPublication.sha256")
}
