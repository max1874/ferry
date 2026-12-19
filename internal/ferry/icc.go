package ferry

import (
	"bufio"
	"bytes"
	"compress/zlib"
	"encoding/binary"
	"io"
)

// A JPEG carries an ICC profile in APP2 segments; one segment holds this much.
const maxSingleSegmentICC = 0xffff - 2 - 14

var iccMarker = []byte("ICC_PROFILE\x00")

// usableICC admits a whole RGB profile that fits one APP2 segment. Ferry's renderings are RGB,
// so a gray or CMYK profile would misdescribe them; such sources keep the unmarked sRGB reading.
func usableICC(p []byte) bool {
	return len(p) >= 132 && len(p) <= maxSingleSegmentICC && int(binary.BigEndian.Uint32(p)) == len(p) &&
		string(p[16:20]) == "RGB " && string(p[36:40]) == "acsp"
}

// withICC marks an encoded JPEG with its source's colour profile, so every client shows a
// Display P3 photo in its own colours instead of reading its values as sRGB.
func withICC(encoded, profile []byte) []byte {
	if !usableICC(profile) || len(encoded) < 2 || encoded[0] != 0xff || encoded[1] != 0xd8 {
		return encoded
	}
	segment := make([]byte, 0, 4+len(iccMarker)+2+len(profile))
	segment = append(segment, 0xff, 0xe2)
	segment = binary.BigEndian.AppendUint16(segment, uint16(2+len(iccMarker)+2+len(profile)))
	segment = append(segment, iccMarker...)
	segment = append(segment, 1, 1)
	segment = append(segment, profile...)
	out := make([]byte, 0, len(encoded)+len(segment))
	return append(append(append(out, encoded[:2]...), segment...), encoded[2:]...)
}

// sourceICC reads the profile of a PNG, JPEG or WebP from its header; HEIC and AVIF report
// theirs while decoding. Anything unreadable means no profile.
func sourceICC(r io.Reader, format string) []byte {
	br := bufio.NewReader(r)
	var p []byte
	switch format {
	case "png":
		p = pngICC(br)
	case "jpeg":
		p = jpegICC(br)
	case "webp":
		p = webpICC(br)
	}
	if !usableICC(p) {
		return nil
	}
	return p
}

func pngICC(r *bufio.Reader) []byte {
	if _, err := r.Discard(8); err != nil {
		return nil
	}
	var head [8]byte
	for {
		if _, err := io.ReadFull(r, head[:]); err != nil {
			return nil
		}
		size, typ := binary.BigEndian.Uint32(head[:4]), string(head[4:])
		switch typ {
		case "IDAT", "IEND":
			return nil
		case "iCCP":
			if size > 1<<20 {
				return nil
			}
			chunk := make([]byte, size)
			if _, err := io.ReadFull(r, chunk); err != nil {
				return nil
			}
			// Profile name, NUL, compression method 0 (zlib), compressed profile.
			name := bytes.IndexByte(chunk, 0)
			if name < 0 || name+2 > len(chunk) || chunk[name+1] != 0 {
				return nil
			}
			z, err := zlib.NewReader(bytes.NewReader(chunk[name+2:]))
			if err != nil {
				return nil
			}
			p, err := io.ReadAll(io.LimitReader(z, maxSingleSegmentICC+1))
			if err != nil {
				return nil
			}
			return p
		}
		if _, err := r.Discard(int(size) + 4); err != nil {
			return nil
		}
	}
}

func jpegICC(r *bufio.Reader) []byte {
	if _, err := r.Discard(2); err != nil {
		return nil
	}
	parts := map[byte][]byte{}
	count := 0
	for {
		var head [4]byte
		if _, err := io.ReadFull(r, head[:]); err != nil || head[0] != 0xff {
			return nil
		}
		marker, size := head[1], int(binary.BigEndian.Uint16(head[2:]))
		if marker == 0xda || marker == 0xd9 || size < 2 {
			break
		}
		if marker != 0xe2 || size < 2+len(iccMarker)+2 {
			if _, err := r.Discard(size - 2); err != nil {
				return nil
			}
			continue
		}
		body := make([]byte, size-2)
		if _, err := io.ReadFull(r, body); err != nil {
			return nil
		}
		if !bytes.HasPrefix(body, iccMarker) {
			continue
		}
		seq, total := body[len(iccMarker)], int(body[len(iccMarker)+1])
		if seq == 0 || int(seq) > total || count != 0 && total != count {
			return nil
		}
		count = total
		parts[seq] = body[len(iccMarker)+2:]
	}
	var p []byte
	for seq := 1; seq <= count; seq++ {
		part, ok := parts[byte(seq)]
		if !ok || len(p)+len(part) > maxSingleSegmentICC {
			return nil
		}
		p = append(p, part...)
	}
	return p
}

func webpICC(r *bufio.Reader) []byte {
	var head [12]byte
	if _, err := io.ReadFull(r, head[:]); err != nil || string(head[:4]) != "RIFF" || string(head[8:]) != "WEBP" {
		return nil
	}
	for {
		var chunk [8]byte
		if _, err := io.ReadFull(r, chunk[:]); err != nil {
			return nil
		}
		typ, size := string(chunk[:4]), int(binary.LittleEndian.Uint32(chunk[4:]))
		switch typ {
		case "ICCP":
			if size > maxSingleSegmentICC {
				return nil
			}
			p := make([]byte, size)
			if _, err := io.ReadFull(r, p); err != nil {
				return nil
			}
			return p
		case "VP8X":
		default:
			// The profile chunk precedes the image data, so none follows from here.
			return nil
		}
		if _, err := r.Discard(size + size&1); err != nil {
			return nil
		}
	}
}
