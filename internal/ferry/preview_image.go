package ferry

import (
	"bytes"
	"image/jpeg"
	"image/png"
)

// Decode the whole raster, not just its magic or dimensions. Re-encoding
// strips ancillary chunks, animation, metadata and trailing non-image bytes.
func decodePreviewImage(data []byte, typ string) *previewImage {
	if len(data) == 0 || len(data) > previewByteLimit {
		return nil
	}
	config, decode := jpeg.DecodeConfig, jpeg.Decode
	switch typ {
	case "image/png":
		config, decode = png.DecodeConfig, png.Decode
	case "image/jpeg":
	default:
		return nil
	}
	r := bytes.NewReader(data)
	cfg, err := config(r)
	if err != nil || cfg.Width < 1 || cfg.Height < 1 || cfg.Width > 2048 || cfg.Height > 2048 || cfg.Width*cfg.Height > 2<<20 {
		return nil
	}
	r.Reset(data)
	img, err := decode(r)
	if err != nil {
		return nil
	}
	var out previewImageBuffer
	if typ == "image/png" {
		err = (&png.Encoder{CompressionLevel: png.BestSpeed}).Encode(&out, img)
	} else {
		err = jpeg.Encode(&out, img, nil)
	}
	if err != nil {
		return nil
	}
	return &previewImage{Type: typ, Data: out.buf.Bytes()}
}

type previewImageBuffer struct{ buf bytes.Buffer }

func (b *previewImageBuffer) Write(p []byte) (int, error) {
	if len(p) > previewByteLimit-b.buf.Len() {
		return 0, ErrTooLarge
	}
	return b.buf.Write(p)
}
