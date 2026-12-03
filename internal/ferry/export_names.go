package ferry

import (
	"path"
	"strings"
)

// The original name belongs in the transcript, not in a filesystem path.
// ASCII avoids provider-specific Unicode normalization and byte truncation;
// the mandatory ID prefix prevents case collisions and Windows device names.
func exportBasename(original string) string {
	const maxBytes = 120 // whole component <= 153 bytes including ID + hyphen
	name := strings.Map(func(r rune) rune {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '.' || r == '-' || r == '_' {
			return r
		}
		return '_'
	}, original)
	name = strings.Trim(name, ".")
	if len(name) > maxBytes {
		ext := path.Ext(name)
		if len(ext) > 16 {
			ext = "" // not a short, useful extension
		}
		name = strings.TrimRight(name[:maxBytes-len(ext)], ".") + ext
	}
	if name == "" {
		return "file"
	}
	return name
}
