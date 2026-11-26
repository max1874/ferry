package ferry

import (
	"errors"
	"fmt"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"strings"
)

// uploadFile is a single file part. The store publishes a blob only after a
// successful copy, so EOF here must mean the whole form has been validated,
// not just that the first part ended.
type uploadFile struct {
	*multipart.Part
	parts *multipart.Reader
	body  io.Reader
}

func openUpload(w http.ResponseWriter, r *http.Request) (*uploadFile, error) {
	const maxBody = MaxFileBytes + multipartOverhead
	if r.ContentLength > maxBody {
		return nil, fmt.Errorf("%w: upload body exceeds %d bytes", ErrTooLarge, maxBody)
	}
	mediaType, params, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	boundary := params["boundary"]
	if err != nil || mediaType != "multipart/form-data" || boundary == "" || len(boundary) > 70 {
		return nil, fmt.Errorf("%w: expected multipart form data with a boundary", ErrInvalid)
	}
	body := http.MaxBytesReader(w, r.Body, maxBody)
	// NextPart may return plain EOF both at a closing boundary and in a
	// truncated second part's MIME headers. Terminate any pending header
	// block at transport EOF: a second part then parses or fails, but can
	// never look like a closing boundary. This cannot synthesize a boundary.
	parts := multipart.NewReader(io.MultiReader(body, strings.NewReader("\r\n\r\n")), boundary)
	part, err := parts.NextPart()
	if err != nil || part.FormName() != "file" || part.FileName() == "" {
		return nil, uploadFormError(err)
	}
	return &uploadFile{Part: part, parts: parts, body: body}, nil
}

func (f *uploadFile) Read(p []byte) (int, error) {
	n, err := f.Part.Read(p)
	if err == nil {
		return n, nil
	}
	if err == io.EOF {
		_, err = f.parts.NextPart()
		if err == io.EOF {
			// MIME permits an epilogue. Include it in the request limit even
			// when there was no Content-Length (e.g. chunked transfer).
			if _, err = io.Copy(io.Discard, f.body); err == nil {
				return n, io.EOF
			}
		}
	}
	return n, uploadFormError(err)
}

func uploadFormError(err error) error {
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) || errors.Is(err, multipart.ErrMessageTooLarge) {
		return fmt.Errorf("%w: file upload is too large", ErrTooLarge)
	}
	return fmt.Errorf("%w: multipart body must contain exactly one complete file part named file", ErrInvalid)
}
