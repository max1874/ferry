package ferry

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"time"
	"unicode"
)

type previewKind string

const (
	previewHTML      previewKind = "text/html"
	previewPhoto     previewKind = "image/png, image/jpeg"
	previewJSON      previewKind = "application/json"
	previewWatchHead previewKind = "youtube-watch-head" // HTML prefix only, not an Accept value

	previewByteLimit = 256 << 10
	previewJSONLimit = 16 << 10
)

// One request, one resolution, one pinned socket. No default transport,
// proxy, cookie jar, redirect handling, shared connection pool or client headers.
type previewWeb struct {
	lookup     func(context.Context, string, string) ([]netip.Addr, error)
	interfaces func() ([]net.Addr, error)
	dial       func(context.Context, string, string) (net.Conn, error)
	roots      *x509.CertPool // nil: system roots; package tests trust only their controlled TLS publisher.
}

func publicPreviewWeb() previewWeb {
	return previewWeb{
		lookup:     (&net.Resolver{PreferGo: true, StrictErrors: true}).LookupNetIP,
		interfaces: net.InterfaceAddrs,
		dial:       (&net.Dialer{Timeout: 3 * time.Second}).DialContext,
	}
}

func safeURLText(raw string) bool {
	if len(raw) == 0 || len(raw) > maxPreviewURL || strings.ContainsAny(raw, `<>"`) || strings.ContainsFunc(raw, unicode.IsSpace) {
		return false
	}
	decoded, err := url.PathUnescape(raw)
	return err == nil && !strings.ContainsFunc(decoded, func(r rune) bool { return r == '\\' || unicode.IsControl(r) || unicode.Is(unicode.Cf, r) })
}

func previewURL(raw string) *url.URL {
	if !safeURLText(raw) {
		return nil
	}
	u, err := url.Parse(raw)
	if err != nil || u.User != nil || u.Opaque != "" || u.Scheme != "http" && u.Scheme != "https" {
		return nil
	}
	// Admit ASCII DNS names (including literal punycode), not browser/IDNA fixups.
	if strings.ContainsFunc(u.Host, func(r rune) bool { return r > unicode.MaxASCII }) {
		return nil
	}
	host := strings.ToLower(u.Hostname())
	authority := host
	if ip, err := netip.ParseAddr(host); err == nil {
		if !publicAddress(ip) {
			return nil
		}
		if ip.Is6() {
			authority = "[" + host + "]"
		}
	} else if !publicHostname(host) {
		return nil
	}
	port := "80"
	if u.Scheme == "https" {
		port = "443"
	}
	if !strings.EqualFold(u.Host, authority) && !strings.EqualFold(u.Host, authority+":"+port) {
		return nil
	}
	u.Host = authority
	return u
}

func publicHostname(host string) bool {
	if !strings.Contains(host, ".") || len(host) > 253 {
		return false
	}
	for _, label := range strings.Split(host, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, c := range label {
			if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
				return false
			}
		}
	}
	tld := host[strings.LastIndexByte(host, '.')+1:]
	if tld[0] < 'a' || tld[0] > 'z' {
		return false
	}
	switch tld {
	case "local", "localhost", "localdomain", "localdomain4", "localdomain6", "localnet", "lan", "internal", "intranet", "corp", "home", "private", "arpa", "test", "example", "invalid", "alt", "onion":
		return false
	}
	return true
}

// IsGlobalUnicast alone includes private, shared, documentation, benchmark
// and numerous IANA special-purpose blocks. Admit IPv6 only from 2000::/3,
// minus special allocations (including transition mechanisms).
var previewExcluded = func() []netip.Prefix {
	var result []netip.Prefix
	for _, s := range strings.Fields(`0.0.0.0/8 100.64.0.0/10 168.63.129.16/32
		192.0.0.0/24 192.0.2.0/24 192.31.196.0/24 192.52.193.0/24 192.88.99.0/24
		192.175.48.0/24 198.18.0.0/15 198.51.100.0/24 203.0.113.0/24 240.0.0.0/4
		2001::/23 2001:db8::/32 2002::/16 2620:4f:8000::/48 3ffe::/16 3fff::/20`) {
		result = append(result, netip.MustParsePrefix(s))
	}
	return result
}()

func publicAddress(ip netip.Addr) bool {
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Zone() != "" || ip.Is6() && ip.As16()[0]&0xe0 != 0x20 {
		return false
	}
	for _, p := range previewExcluded {
		if p.Contains(ip) {
			return false
		}
	}
	return true
}

func (web previewWeb) destination(ctx context.Context, host string) (netip.Addr, bool) {
	ip, err := netip.ParseAddr(host)
	ips := []netip.Addr{ip}
	if err != nil {
		// Absolute DNS name: never expand via the machine's search domains.
		ips, err = web.lookup(ctx, "ip", host+".")
		if err != nil || len(ips) == 0 || len(ips) > 64 {
			return netip.Addr{}, false
		}
	}
	local, err := web.interfaces()
	if err != nil || len(local) == 0 {
		return netip.Addr{}, false
	}
	for _, addr := range ips {
		if !publicAddress(addr.Unmap()) {
			return netip.Addr{}, false
		}
	}
	for _, nic := range local {
		p, err := netip.ParsePrefix(nic.String())
		if err != nil {
			return netip.Addr{}, false
		}
		for _, addr := range ips {
			if p.Contains(addr.Unmap()) || p.Addr().Unmap() == addr.Unmap() {
				return netip.Addr{}, false
			}
		}
	}
	return ips[0].Unmap(), true
}

func previewImageURL(page *url.URL, raw string) *url.URL {
	if !safeURLText(raw) || strings.HasPrefix(raw, "#") {
		return nil
	}
	ref, err := url.Parse(raw)
	if err != nil || ref.User != nil || ref.Host == "" && (ref.Scheme != "" || strings.HasPrefix(raw, "//")) {
		return nil
	}
	img := previewURL(page.ResolveReference(ref).String())
	if img == nil || img.Scheme != page.Scheme || img.Host != page.Host {
		return nil
	}
	return img
}

// Only HTML may be read as a prefix. JSON and images must fit in full.
// RoundTrip performs a single request and never follows Location.
func (web previewWeb) read(ctx context.Context, u *url.URL, kind previewKind) ([]byte, string) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	ip, ok := web.destination(ctx, u.Hostname())
	if !ok {
		return nil, ""
	}
	port := "80"
	if u.Scheme == "https" {
		port = "443"
	}
	addr := net.JoinHostPort(ip.String(), port)
	tr := &http.Transport{
		DialContext:       func(_ context.Context, _, _ string) (net.Conn, error) { return web.dial(ctx, "tcp", addr) },
		DisableKeepAlives: true, DisableCompression: true, MaxResponseHeaderBytes: 32 << 10,
		TLSHandshakeTimeout: 3 * time.Second, ResponseHeaderTimeout: 4 * time.Second,
		TLSClientConfig: &tls.Config{RootCAs: web.roots},
	}
	defer tr.CloseIdleConnections()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return nil, ""
	}
	req.Header.Set("Accept-Encoding", "identity")
	accept := string(kind)
	if kind == previewWatchHead {
		accept = string(previewHTML)
	}
	req.Header.Set("Accept", accept)
	res, err := tr.RoundTrip(req)
	if err != nil {
		return nil, ""
	}
	defer res.Body.Close()
	enc := res.Header.Values("Content-Encoding")
	if res.StatusCode != http.StatusOK || len(res.Header.Values("Content-Type")) != 1 || len(enc) > 1 || len(enc) == 1 && !strings.EqualFold(enc[0], "identity") {
		return nil, ""
	}
	typ, params, err := mime.ParseMediaType(res.Header.Get("Content-Type"))
	if err != nil {
		return nil, ""
	}
	limit := int64(previewByteLimit)
	switch kind {
	case previewPhoto:
		if typ != "image/png" && typ != "image/jpeg" {
			return nil, ""
		}
	case previewJSON, previewHTML, previewWatchHead:
		if typ != accept || params["charset"] != "" && !strings.EqualFold(params["charset"], "utf-8") && !strings.EqualFold(params["charset"], "us-ascii") {
			return nil, ""
		}
		if kind == previewWatchHead {
			return readWatchHeadPrefix(res.Body), typ
		}
		if kind == previewJSON {
			limit = previewJSONLimit
		}
	default:
		return nil, ""
	}
	readLimit := limit
	if kind != previewHTML {
		if res.ContentLength > limit {
			return nil, ""
		}
		readLimit++ // distinguish exactly-at-limit from an incomplete prefix
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, readLimit))
	if err != nil || int64(len(data)) > limit {
		return nil, ""
	}
	return data, typ
}
