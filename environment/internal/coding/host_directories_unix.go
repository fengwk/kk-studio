//go:build !windows

package coding

func pickerRoots(string) ([]string, error) { return []string{"/"}, nil }
