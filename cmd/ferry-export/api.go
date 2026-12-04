package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"github.com/max1874/ferry/internal/limits"
)

type apiClient struct {
	origin, token string
	client        *http.Client
}

func private(ip net.IP) bool { return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() }

func newAPI(raw string) (*apiClient, error) {
	invalid := errors.New("-server must be a bare private HTTP(S) origin without credentials, path, query or fragment")
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "http" && u.Scheme != "https" || u.Hostname() == "" || u.User != nil || strings.ContainsAny(raw, "?#%\\") || u.Path != "" && u.Path != "/" || strings.HasSuffix(u.Host, ":") {
		return nil, invalid
	}
	host := strings.ToLower(u.Hostname())
	ip := net.ParseIP(host)
	v6 := strings.Contains(host, ":")
	if strings.HasPrefix(u.Host, "[") != v6 || v6 && ip == nil || ip != nil && !private(ip) {
		return nil, invalid
	}
	port := u.Port()
	if port != "" {
		p, err := strconv.Atoi(port)
		if err != nil || p < 1 || p > 65535 {
			return nil, invalid
		}
		port = strconv.Itoa(p)
	}
	if port != "" && !(u.Scheme == "http" && port == "80" || u.Scheme == "https" && port == "443") {
		host = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	// Check the actual resolved address on *every dial*, not just in a DNS
	// preflight. Keep the original hostname for Host and TLS verification.
	dialer := &net.Dialer{Timeout: 15 * time.Second, ControlContext: func(_ context.Context, _, addr string, _ syscall.RawConn) error {
		h, _, err := net.SplitHostPort(addr)
		if err != nil || !private(net.ParseIP(h)) {
			return errors.New("non-private peer")
		}
		return nil
	}}
	return &apiClient{origin: u.Scheme + "://" + host, client: &http.Client{
		Transport: &http.Transport{DialContext: dialer.DialContext, TLSHandshakeTimeout: 15 * time.Second, ResponseHeaderTimeout: 30 * time.Second, DisableCompression: true}, // no environment proxy
		// No whole-request timeout: a large original may take hours. The
		// server ends a stalled transfer within its own size-scaled budget.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}, nil
}

// Paths are constructed here, never resolved from arbitrary server URLs. Don't
// relay response bodies, redirects or transport errors containing remote text.
func (a *apiClient) request(ctx context.Context, method, path string, body io.Reader, status int) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, a.origin+path, body)
	if err != nil {
		return nil, errors.New("invalid request")
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	} else {
		req.Header.Set("Authorization", "Bearer "+a.token)
	}
	resp, err := a.client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, errors.New("connection failed; check private address, TLS and server availability")
	}
	if resp.StatusCode != status {
		resp.Body.Close()
		switch resp.StatusCode {
		case http.StatusConflict:
			return nil, errors.New("snapshot changed; run again to refresh it")
		case http.StatusUnauthorized:
			if body != nil {
				return nil, errors.New("join rejected; supply FERRY_ACCESS_PASSWORD through the environment")
			}
			return nil, errors.New("device token rejected; check FERRY_DEVICE_TOKEN or remove the saved token to rejoin")
		}
		return nil, fmt.Errorf("unexpected HTTP status %d", resp.StatusCode)
	}
	return resp, nil
}

func decodeResponse(resp *http.Response, limit int64, v any) error {
	defer resp.Body.Close()
	r := &io.LimitedReader{R: resp.Body, N: limit + 1}
	d := json.NewDecoder(r)
	if d.Decode(v) != nil || d.Decode(new(struct{})) != io.EOF || r.N == 0 {
		return errors.New("invalid or oversized JSON response")
	}
	return nil
}

var tokenRE = regexp.MustCompile(`^[A-Za-z0-9_-]{1,512}$`)

func (a *apiClient) join(ctx context.Context, password string) (string, error) {
	if len(password) > 256 || !utf8.ValidString(password) {
		return "", errors.New("invalid FERRY_ACCESS_PASSWORD (maximum 256 UTF-8 bytes)")
	}
	body, _ := json.Marshal(map[string]string{"device_name": "Ferry Export", "password": password})
	r, err := a.request(ctx, "POST", "/api/v1/access/join", bytes.NewReader(body), http.StatusCreated)
	if err != nil {
		return "", err
	}
	var joined struct{ Token string }
	if err := decodeResponse(r, 8<<10, &joined); err != nil || !tokenRE.MatchString(joined.Token) {
		return "", errors.New("invalid join response")
	}
	return joined.Token, nil
}

type page struct {
	ArchiveID string    `json:"archive_id"`
	Revision  string    `json:"revision"`
	Items     pageItems `json:"items"`
	Next      *int64    `json:"next_cursor"`
	More      *bool     `json:"has_more"`
}

// Bound the decoded item count as well as wire bytes: a small JSON object
// repeated many times must not expand into an unbounded slice of structs.
type pageItems []item

func (items *pageItems) UnmarshalJSON(b []byte) error {
	d := json.NewDecoder(bytes.NewReader(b))
	if tok, err := d.Token(); err != nil || tok != json.Delim('[') {
		return errors.New("expected items array")
	}
	*items = make(pageItems, 0, 25)
	for d.More() {
		var it item
		if len(*items) == 25 || d.Decode(&it) != nil {
			return errors.New("invalid items array")
		}
		*items = append(*items, it)
	}
	return nil // encoding/json already validated the enclosing array
}

type item struct {
	ID       string
	Sequence int64
	Entry    string
	File     *attachment
}
type attachment struct {
	Name, Path string
	Size       *int64
	URL        string `json:"download_url"`
}

var (
	idRE       = regexp.MustCompile(`^[0-9a-f]{32}$`)
	revisionRE = regexp.MustCompile(`^[A-Za-z0-9._~-]{1,512}$`)
	basenameRE = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,120}$`)
)

func (a *apiClient) page(ctx context.Context, after int64, archive, revision string) (*page, error) {
	path := fmt.Sprintf("/api/v1/export?after=%d&limit=25", after)
	if revision != "" {
		path += "&revision=" + url.QueryEscape(revision)
	}
	r, err := a.request(ctx, "GET", path, nil, http.StatusOK)
	if err != nil {
		return nil, err
	}
	var p page
	// At most 25 entries of 64 KiB each, including worst-case JSON escaping.
	if err := decodeResponse(r, 11<<20, &p); err != nil {
		return nil, err
	}
	if !idRE.MatchString(p.ArchiveID) || !revisionRE.MatchString(p.Revision) || p.Items == nil || p.Next == nil || p.More == nil || *p.More && len(p.Items) == 0 {
		return nil, errors.New("invalid export page")
	}
	if revision != "" && (revision != p.Revision || archive != p.ArchiveID) {
		return nil, errors.New("inconsistent snapshot; run again")
	}
	for _, it := range p.Items {
		if !idRE.MatchString(it.ID) || it.Sequence <= after || it.Entry == "" || len(it.Entry) > 68<<10 {
			return nil, errors.New("invalid export entry or sequence")
		}
		after = it.Sequence
		if f := it.File; f != nil {
			base, ok := strings.CutPrefix(f.Path, "files/"+it.ID+"-")
			if !ok || !basenameRE.MatchString(base) || strings.HasSuffix(base, ".") || f.Name == "" || len(f.Name) > 255 || f.Size == nil || *f.Size < 0 || *f.Size > limits.MaxFileBytes || f.URL != "/api/v1/files/"+it.ID {
				return nil, errors.New("invalid attachment path, size or download URL")
			}
		}
	}
	if *p.Next != after {
		return nil, errors.New("invalid export cursor")
	}
	return &p, nil
}
