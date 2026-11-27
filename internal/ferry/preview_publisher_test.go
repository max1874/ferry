package ferry

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"time"
)

// Package tests (including a browser-driven server) can assign this web.read
// to s.readPreview. Only DNS/interface enumeration and the socket destination
// are faked. Real HTTP, TLS hostname verification, bounds, policy and parser.
func controlledPreviewPublisher(t *testing.T, handler http.Handler, hosts ...string) previewWeb {
	t.Helper()
	pub, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), DNSNames: hosts,
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, pub, key)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(cert)
	plain := httptest.NewServer(handler)
	t.Cleanup(plain.Close)
	secure := httptest.NewUnstartedServer(handler)
	secure.TLS = &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}}}
	secure.StartTLS()
	t.Cleanup(secure.Close)
	return previewWeb{
		roots: roots,
		lookup: func(ctx context.Context, network, host string) ([]netip.Addr, error) {
			if _, ok := ctx.Deadline(); !ok || network != "ip" || !strings.HasSuffix(host, ".") || !slices.Contains(hosts, strings.TrimSuffix(host, ".")) {
				t.Errorf("unexpected resolution: %s %q", network, host)
				return nil, errors.New("unexpected test host")
			}
			return []netip.Addr{netip.MustParseAddr("93.184.216.34")}, nil
		},
		interfaces: func() ([]net.Addr, error) {
			return []net.Addr{&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)}}, nil
		},
		dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			var target net.Addr
			switch address {
			case "93.184.216.34:80":
				target = plain.Listener.Addr()
			case "93.184.216.34:443":
				target = secure.Listener.Addr()
			default:
				t.Errorf("unexpected pinned address: %q", address)
				return nil, errors.New("unexpected test address")
			}
			return (&net.Dialer{}).DialContext(ctx, network, target.String())
		},
	}
}
