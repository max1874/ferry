package ferry

import (
	"encoding/binary"
	"image"
	"io"
)

// EXIF is optional and untrusted. Read at most 256 KiB of JPEG headers and
// accept only an in-bounds, single SHORT Orientation tag in IFD0.
func jpegOrientation(r io.ReadSeeker) int {
	if _, err := r.Seek(0, io.SeekStart); err != nil {
		return 1
	}
	data, err := io.ReadAll(io.LimitReader(r, 256<<10))
	if err != nil || len(data) < 4 || data[0] != 255 || data[1] != 216 {
		return 1
	}
	for pos := 2; pos+4 <= len(data); {
		if data[pos] != 255 {
			return 1
		}
		for pos < len(data) && data[pos] == 255 {
			pos++
		}
		if pos >= len(data) {
			break
		}
		marker := data[pos]
		pos++
		if marker == 0xda || marker == 0xd9 {
			break
		}
		if marker == 0x01 || marker >= 0xd0 && marker <= 0xd7 {
			continue
		}
		if pos+2 > len(data) {
			break
		}
		length := int(binary.BigEndian.Uint16(data[pos:]))
		if length < 2 || length > len(data)-pos {
			break
		}
		payload := data[pos+2 : pos+length]
		pos += length
		if marker != 0xe1 || len(payload) < 14 || string(payload[:6]) != "Exif\x00\x00" {
			continue
		}
		tiff := payload[6:]
		var order binary.ByteOrder
		switch string(tiff[:2]) {
		case "II":
			order = binary.LittleEndian
		case "MM":
			order = binary.BigEndian
		default:
			return 1
		}
		if order.Uint16(tiff[2:]) != 42 {
			return 1
		}
		offset := uint64(order.Uint32(tiff[4:]))
		if offset > uint64(len(tiff)-2) {
			return 1
		}
		count := int(order.Uint16(tiff[offset:]))
		for p, n := int(offset)+2, 0; n < count && p+12 <= len(tiff); p, n = p+12, n+1 {
			if order.Uint16(tiff[p:]) == 0x112 && order.Uint16(tiff[p+2:]) == 3 && order.Uint32(tiff[p+4:]) == 1 {
				value := int(order.Uint16(tiff[p+8:]))
				if value >= 1 && value <= 8 {
					return value
				}
				return 1
			}
		}
	}
	return 1
}

// Rotate the small result, never allocate a second full-resolution raster.
func orientThumbnail(src *image.RGBA, orientation int) *image.RGBA {
	if orientation < 2 || orientation > 8 {
		return src
	}
	w, h := src.Bounds().Dx(), src.Bounds().Dy()
	ow, oh := w, h
	if orientation >= 5 {
		ow, oh = h, w
	}
	dst := image.NewRGBA(image.Rect(0, 0, ow, oh))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			dx, dy := x, y
			switch orientation {
			case 2:
				dx = w - 1 - x
			case 3:
				dx, dy = w-1-x, h-1-y
			case 4:
				dy = h - 1 - y
			case 5:
				dx, dy = y, x
			case 6:
				dx, dy = h-1-y, x
			case 7:
				dx, dy = h-1-y, w-1-x
			case 8:
				dx, dy = y, w-1-x
			}
			dst.SetRGBA(dx, dy, src.RGBAAt(x, y))
		}
	}
	return dst
}
