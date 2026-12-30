package lsp

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"context"
	"errors"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

func archivePath(name string) bool {
	return name != "." && fs.ValidPath(name) && !strings.ContainsAny(name, "\\:\x00")
}

// extract accepts only regular files and directories. The staging root is
// private, and os.Root also confines all archive-controlled paths to it.
func extract(ctx context.Context, format, archive, dest string) error {
	root, err := os.OpenRoot(dest)
	if err != nil {
		return err
	}
	defer root.Close()
	var count int
	var total int64
	put := func(name string, mode fs.FileMode, size int64, reader io.Reader) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		count++
		if count > 100_000 || size < 0 || size > (3<<30)-total {
			return errors.New("LSP archive exceeds limits")
		}
		total += size
		if mode.IsDir() && (name == "." || name == "./") {
			return nil
		}
		name = strings.TrimPrefix(name, "./")
		if mode.IsDir() {
			name = strings.TrimSuffix(name, "/")
		}
		if !archivePath(name) {
			return errors.New("invalid LSP archive path")
		}
		path, err := filepath.Localize(name)
		if err != nil {
			return err
		}
		if mode.IsDir() {
			return root.MkdirAll(path, 0700)
		}
		if !mode.IsRegular() {
			return errors.New("unsupported LSP archive entry type")
		}
		if err := root.MkdirAll(filepath.Dir(path), 0700); err != nil {
			return err
		}
		file, err := root.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600|(mode.Perm()&0100))
		if err != nil {
			return err
		}
		n, copyErr := io.Copy(file, io.LimitReader(contextReader{ctx, reader}, size+1))
		if n != size {
			copyErr = errors.Join(copyErr, errors.New("invalid LSP archive entry size"))
		}
		return errors.Join(copyErr, file.Close())
	}
	if format == "zip" {
		reader, err := zip.OpenReader(archive)
		if err != nil {
			return err
		}
		defer reader.Close()
		for _, f := range reader.File {
			if f.Mode().IsDir() {
				if err := put(f.Name, f.Mode(), 0, nil); err != nil {
					return err
				}
				continue
			}
			body, err := f.Open()
			if err != nil {
				return err
			}
			err = errors.Join(put(f.Name, f.Mode(), int64(f.UncompressedSize64), body), body.Close())
			if err != nil {
				return err
			}
		}
		return nil
	}
	file, err := os.Open(archive)
	if err != nil {
		return err
	}
	defer file.Close()
	compressed, err := gzip.NewReader(contextReader{ctx, file})
	if err != nil {
		return err
	}
	defer compressed.Close()
	reader := tar.NewReader(compressed)
	for {
		h, err := reader.Next()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		if h.Typeflag != tar.TypeReg && h.Typeflag != tar.TypeDir {
			return errors.New("unsupported LSP tar entry type")
		}
		if err := put(h.Name, h.FileInfo().Mode(), h.Size, reader); err != nil {
			return err
		}
	}
}
