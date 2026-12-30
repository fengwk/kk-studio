package id

import "testing"

func TestCanonicalDecimalIDs(t *testing.T) {
	for text, want := range map[string]int64{
		"1": 1, "9007199254740992": 9007199254740992, "9007199254740993": 9007199254740993,
		"9223372036854775807": 9223372036854775807,
	} {
		if got, err := Parse(text); err != nil || got != want || !Valid(text) {
			t.Errorf("Parse(%q) = %d, %v; want %d", text, got, err, want)
		}
	}
	for _, text := range []string{"", "0", "01", "+1", "-1", "1.0", "1e3", "１", "1\n", " 1", "9223372036854775808"} {
		if got, err := Parse(text); err == nil || got != 0 || Valid(text) {
			t.Errorf("invalid ID %q accepted: %d, %v", text, got, err)
		}
	}
}
