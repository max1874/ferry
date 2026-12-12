package ferry

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/max1874/ferry/internal/webui"
)

const (
	maxJSONBody       = 512 << 10
	multipartOverhead = 1 << 20
)

type server struct {
	store       *Store
	logger      *log.Logger
	accessMu    sync.Mutex
	now         func() time.Time
	links       downloadLinks
	zipLinks    zipLinks
	readPreview func(context.Context, *url.URL, previewKind) ([]byte, string)
	previews    previewSlots
	// Transient connector progress for the managed timeline; memory only.
	aiProgress   *aiProgressHub
	progressWait time.Duration
}

type HandlerOptions struct {
	AllowLANHosts bool
	// TrustedOrigin is the browser origin of a reverse proxy in front of Ferry,
	// such as "https://ferry.example.com". Empty disables proxy access.
	TrustedOrigin string
	Logger        *log.Logger
	// Tests shorten the live progress long-poll; zero uses the default.
	progressWait time.Duration
}

func NewHandler(store *Store, options HandlerOptions) http.Handler {
	return newHandler(store, options, time.Now)
}

func newHandler(store *Store, options HandlerOptions, now func() time.Time) http.Handler {
	if options.Logger == nil {
		options.Logger = log.Default()
	}
	boundary := boundaryPolicy{allowLANHosts: options.AllowLANHosts}
	if options.TrustedOrigin != "" {
		origin, err := ParseTrustedOrigin(options.TrustedOrigin)
		if err != nil {
			panic(err)
		}
		boundary.trusted = &origin
	}
	s := &server{
		store: store, logger: options.Logger, now: now,
		links:        downloadLinks{entries: map[[32]byte]downloadLink{}},
		readPreview:  publicPreviewWeb().read,
		aiProgress:   newAIProgressHub(now),
		progressWait: aiProgressDefaultWait,
	}
	if options.progressWait > 0 {
		s.progressWait = options.progressWait
	}
	return s.routes(boundary)
}

func (s *server) routes(boundary boundaryPolicy) http.Handler {
	api := newProtectedAPI()
	s.registerTimelineRoutes(api)
	s.registerTagRoutes(api)
	api.HandleFunc("GET /api/v1/session", s.session)
	api.route("POST /api/v1/image-previews/validate", readContent, s.validateImagePreviews)
	api.HandleFunc("GET /api/v1/server/storage", s.serverStorage)
	api.HandleFunc("GET /api/v1/downloads/{ticket}/status", s.downloadStatus)
	api.HandleFunc("GET /api/v1/devices", s.listDevices)
	api.HandleFunc("DELETE /api/v1/devices/{device_id}", s.deleteDevice)
	api.HandleFunc("PUT /api/v1/devices/{device_id}/name", s.putDeviceName)
	api.HandleFunc("DELETE /api/v1/devices/{device_id}/name", s.deleteDeviceName)
	api.HandleFunc("PUT /api/v1/devices/{device_id}/photo", s.putDevicePhoto)
	api.HandleFunc("GET /api/v1/devices/{device_id}/photo", s.getDevicePhoto)
	api.HandleFunc("DELETE /api/v1/devices/{device_id}/photo", s.deleteDevicePhoto)
	api.HandleFunc("GET /api/v1/settings/access", s.accessSettings)
	api.HandleFunc("PUT /api/v1/settings/access", s.updateAccessSettings)
	api.HandleFunc("GET /api/v1/settings/file-limit", s.fileLimitSettings)
	api.HandleFunc("PUT /api/v1/settings/file-limit", s.updateFileLimitSettings)
	api.HandleFunc("GET /api/v1/settings/image-limit", s.imageLimitSettings)
	api.HandleFunc("PUT /api/v1/settings/image-limit", s.updateImageLimitSettings)
	api.HandleFunc("GET /api/v1/settings/link-previews", s.linkPreviewSettings)
	api.HandleFunc("PUT /api/v1/settings/link-previews", s.updateLinkPreviewSettings)
	api.HandleFunc("GET /api/v1/settings/time-zone", s.timeZoneSettings)
	api.HandleFunc("PUT /api/v1/settings/time-zone", s.updateTimeZoneSettings)

	api.route("POST /api/v1/ai/claim", connectorOnly, s.aiClaim)
	api.route("POST /api/v1/ai/attachment", connectorOnly, s.aiAttachment)
	api.route("POST /api/v1/ai/attachment/check", connectorOnly, s.aiAttachmentCheck)
	api.route("POST /api/v1/ai/result", connectorOnly, s.aiResult)
	api.route("POST /api/v1/ai/progress", connectorOnly, s.aiProgressPost)
	api.route("POST /api/v1/ai/menu", connectorOnly, s.aiMenu)
	api.HandleFunc("GET /api/v1/settings/local-ai", s.localAISettings)
	api.HandleFunc("PUT /api/v1/settings/local-ai", s.updateLocalAISettings)
	api.HandleFunc("GET /api/v1/settings/integrations", s.listIntegrations)
	api.HandleFunc("POST /api/v1/settings/integrations", s.createIntegration)
	api.HandleFunc("POST /api/v1/settings/integrations/{integration_id}/regenerate", s.regenerateIntegration)
	api.HandleFunc("DELETE /api/v1/settings/integrations/{integration_id}", s.revokeIntegration)

	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.health)
	mux.HandleFunc("GET /api/v1/access", s.accessStatus)
	mux.HandleFunc("POST /api/v1/access/join", s.join)
	mux.HandleFunc("GET /api/v1/downloads/{ticket}", s.downloadByLink)
	mux.Handle("GET /api/v1/export/downloads/{ticket}", noStore(http.HandlerFunc(s.downloadZIP)))
	mux.Handle("/api/v1/", noStore(s.requireBearer(api)))
	mux.Handle("/", webui.Handler())
	return requestBoundary(securityHeaders(mux), boundary)
}

// TrustedOrigin is a reverse-proxy origin reduced to its scheme and to a host
// with the scheme's default port removed, so it compares equal to Host and
// Origin headers however the proxy or browser spells the port.
type TrustedOrigin struct {
	scheme string
	host   string
}

func (o TrustedOrigin) String() string {
	return o.scheme + "://" + o.host
}

// ParseTrustedOrigin accepts only a bare http or https origin: no credentials,
// path, query or fragment, because browsers never send those in Origin.
func ParseTrustedOrigin(value string) (TrustedOrigin, error) {
	invalid := errors.New("trusted origin must look like https://ferry.example.com")
	parsed, err := url.Parse(value)
	if err != nil || parsed.Opaque != "" || parsed.User != nil || parsed.RawQuery != "" || parsed.ForceQuery || parsed.Fragment != "" || (parsed.Path != "" && parsed.Path != "/") {
		return TrustedOrigin{}, invalid
	}
	scheme := strings.ToLower(parsed.Scheme)
	if scheme != "http" && scheme != "https" || parsed.Hostname() == "" {
		return TrustedOrigin{}, invalid
	}
	if portText := parsed.Port(); portText != "" {
		if port, err := strconv.Atoi(portText); err != nil || port < 1 || port > 65535 {
			return TrustedOrigin{}, invalid
		}
	}
	return TrustedOrigin{scheme: scheme, host: canonicalHost(parsed.Host, scheme)}, nil
}

// canonicalHost lowercases a Host-style value and drops the scheme's default port.
func canonicalHost(hostPort, scheme string) string {
	host, port, err := net.SplitHostPort(hostPort)
	if err != nil {
		host, port = strings.Trim(hostPort, "[]"), ""
	}
	host = strings.ToLower(host)
	if scheme == "http" && port == "80" || scheme == "https" && port == "443" {
		port = ""
	}
	if port != "" {
		return net.JoinHostPort(host, port)
	}
	if strings.Contains(host, ":") {
		return "[" + host + "]"
	}
	return host
}

type boundaryPolicy struct {
	allowLANHosts bool
	trusted       *TrustedOrigin
}

func (p boundaryPolicy) isTrustedHost(hostPort string) bool {
	return p.trusted != nil && hostPort != "" && canonicalHost(hostPort, p.trusted.scheme) == p.trusted.host
}

// isTrustedOriginWrite admits a browser write that a TLS-terminating proxy
// forwarded over HTTP: the single Origin and the Host must both name the
// configured proxy origin.
func (p boundaryPolicy) isTrustedOriginWrite(r *http.Request) bool {
	origins := r.Header.Values("Origin")
	if p.trusted == nil || len(origins) != 1 || !p.isTrustedHost(r.Host) {
		return false
	}
	parsed, err := url.Parse(origins[0])
	if err != nil || parsed.Host == "" || parsed.User != nil || parsed.Path != "" {
		return false
	}
	scheme := strings.ToLower(parsed.Scheme)
	return scheme == p.trusted.scheme && canonicalHost(parsed.Host, scheme) == p.trusted.host
}

func requestBoundary(next http.Handler, policy boundaryPolicy) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !isAllowedHost(r.Host, policy.allowLANHosts) && !policy.isTrustedHost(r.Host) {
			writeError(w, http.StatusMisdirectedRequest, "invalid_host", "Host must be localhost, an allowed IP address, or the trusted origin")
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodHead && r.Method != http.MethodOptions && !sameOriginOrNative(r) && !policy.isTrustedOriginWrite(r) {
			writeError(w, http.StatusForbidden, "cross_origin_denied", "cross-origin writes are not allowed")
			return
		}
		next.ServeHTTP(w, r)
	})
}

func isAllowedHost(hostPort string, allowLANHosts bool) bool {
	host := hostPort
	if parsedHost, _, err := net.SplitHostPort(hostPort); err == nil {
		host = parsedHost
	}
	host = strings.Trim(host, "[]")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	address := net.ParseIP(host)
	if address == nil {
		return false
	}
	return address.IsLoopback() || allowLANHosts && (address.IsPrivate() || address.IsLinkLocalUnicast())
}

func sameOriginOrNative(r *http.Request) bool {
	origins := r.Header.Values("Origin")
	if len(origins) == 0 {
		return true
	}
	if len(origins) != 1 {
		return false
	}
	parsed, err := url.Parse(origins[0])
	expectedScheme := "http"
	if r.TLS != nil {
		expectedScheme = "https"
	}
	return err == nil && parsed.Scheme == expectedScheme && parsed.Host != "" && strings.EqualFold(parsed.Host, r.Host)
}

func securityHeaders(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self' https://i.ytimg.com; frame-src https://www.youtube-nocookie.com/embed/; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
		next.ServeHTTP(w, r)
	})
}

func (s *server) health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

type deviceContextKey struct{}

func (s *server) requireBearer(api *protectedAPI) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		token, ok := requestDeviceToken(r)
		if !ok {
			s.unauthorized(w)
			return
		}
		ctx := r.Context()
		var device Device
		var err error
		if hash, valid := hashDeviceToken(token); valid {
			device, err = s.store.AuthenticateDevice(ctx, hash)
			if err == nil {
				// Only the device's own token is its contact; an integration acting for it is not.
				if seenErr := s.store.markSeen(ctx, deviceSeen(device.ID), s.now()); seenErr != nil {
					s.logger.Printf("%v", seenErr)
				}
			}
			if err == nil && !api.allowsDevice(r) {
				writeError(w, http.StatusForbidden, "insufficient_scope", "this action requires a connector credential")
				return
			}
		} else if strings.HasPrefix(token, integrationTokenPrefix) {
			var credential integrationCredential
			device, credential, err = s.store.integrationLogin(ctx, token)
			if err == nil {
				if seenErr := s.store.markSeen(ctx, integrationSeen(credential.id), s.now()); seenErr != nil {
					s.logger.Printf("%v", seenErr)
				}
			}
			ctx = context.WithValue(ctx, integrationContextKey{}, credential)
			if err == nil && !api.allowsIntegration(r, credential.scope) {
				writeError(w, http.StatusForbidden, "insufficient_scope", "this integration token cannot perform that action")
				return
			}
		} else {
			s.unauthorized(w)
			return
		}
		if errors.Is(err, ErrNotFound) {
			s.unauthorized(w)
			return
		}
		if err != nil {
			s.internalError(w, err)
			return
		}
		ctx = context.WithValue(ctx, deviceContextKey{}, device)
		api.ServeHTTP(w, r.WithContext(ctx))
	})
}

func requestDeviceToken(r *http.Request) (string, bool) {
	authorizationValues := r.Header.Values("Authorization")
	if len(authorizationValues) != 1 {
		return "", false
	}
	scheme, token, found := strings.Cut(authorizationValues[0], " ")
	token = strings.TrimLeft(token, " ")
	if !found || !strings.EqualFold(scheme, "Bearer") {
		return "", false
	}
	return token, token != "" && !strings.ContainsAny(token, " \t\r\n,")
}

func currentDevice(r *http.Request) Device {
	return r.Context().Value(deviceContextKey{}).(Device)
}

func (s *server) unauthorized(w http.ResponseWriter) {
	w.Header().Set("WWW-Authenticate", "Bearer")
	writeError(w, http.StatusUnauthorized, "unauthorized", "connect this device to Ferry")
}

func (s *server) session(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("X-Ferry-Link-Previews", "1")
	w.Header().Set("X-Ferry-File-Groups", "1")
	w.Header().Set("X-Ferry-Export", "1")
	w.Header().Set("X-Ferry-History", "1")
	w.Header().Set("X-Ferry-Preview-Dismissal", "1")
	w.Header().Set("X-Ferry-Text-History", "1")
	w.Header().Set("X-Ferry-Message-Forward", "1")
	w.Header().Set("X-Ferry-Image-Limit", "1")
	w.Header().Set("X-Ferry-Image-Previews", "1")
	w.Header().Set("X-Ferry-Local-AI", "1")
	w.Header().Set("X-Ferry-Replies", "1")
	w.Header().Set("X-Ferry-Reply-Groups", "1")
	w.Header().Set("X-Ferry-Timelines", "1")
	w.Header().Set("X-Ferry-Search", "1")
	w.Header().Set("X-Ferry-Favorites", "1")
	w.Header().Set("X-Ferry-Sender-Names", "1")
	w.Header().Set("X-Ferry-Sender-Photos", "1")
	limit, err := s.store.maxFileBytes(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	previews, err := s.store.linkPreviewsEnabled(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	imageLimit, err := s.store.maxImageBytes(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	zone, err := s.store.timeZone(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"device": currentDevice(r), "max_file_bytes": limit, "max_image_bytes": imageLimit, "link_previews": previews, "time_zone": zone})
}

type accessJoinRequest struct {
	DeviceName strictString
	Password   strictString
}

func (s *server) accessStatus(w http.ResponseWriter, r *http.Request) {
	verifier, err := s.store.AccessPassword(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]bool{"password_required": verifier != nil})
}

func (s *server) join(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("X-Ferry-File-Groups", "1")
	w.Header().Set("X-Ferry-Export", "1")
	w.Header().Set("X-Ferry-History", "1")
	w.Header().Set("X-Ferry-Preview-Dismissal", "1")
	w.Header().Set("X-Ferry-Text-History", "1")
	w.Header().Set("X-Ferry-Message-Forward", "1")
	w.Header().Set("X-Ferry-Image-Limit", "1")
	w.Header().Set("X-Ferry-Image-Previews", "1")
	w.Header().Set("X-Ferry-Local-AI", "1")
	w.Header().Set("X-Ferry-Replies", "1")
	w.Header().Set("X-Ferry-Reply-Groups", "1")
	w.Header().Set("X-Ferry-Timelines", "1")
	w.Header().Set("X-Ferry-Search", "1")
	w.Header().Set("X-Ferry-Favorites", "1")
	w.Header().Set("X-Ferry-Sender-Names", "1")
	w.Header().Set("X-Ferry-Sender-Photos", "1")
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxJSONBody)
	request, err := decodeAccessJoinRequest(r.Body)
	if err != nil {
		var maxBytesError *http.MaxBytesError
		if errors.As(err, &maxBytesError) {
			writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
			return
		}
		writeError(w, http.StatusBadRequest, "invalid_request", "request body must contain only device_name and password")
		return
	}
	name, err := normalizeSenderName(string(request.DeviceName))
	if err != nil {
		s.domainError(w, err)
		return
	}
	deviceKind, err := requestDeviceKind(r, name)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "X-Ferry-Device-Kind must be iphone, ipad, mac, android, windows, or browser")
		return
	}
	password := string(request.Password)
	if password != "" && !validAccessPassword(password) {
		writeError(w, http.StatusBadRequest, "invalid_request", fmt.Sprintf("password must be valid UTF-8 and at most %d bytes", maxAccessPasswordBytes))
		return
	}
	s.accessMu.Lock()
	defer s.accessMu.Unlock()
	verifier, err := s.store.AccessPassword(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	if verifier != nil && !verifyAccessPassword(password, *verifier) {
		writeError(w, http.StatusUnauthorized, "invalid_password", "password is incorrect")
		return
	}
	token, tokenHash, err := newDeviceToken()
	if err != nil {
		s.internalError(w, err)
		return
	}
	device, err := s.store.CreateDeviceWithKind(r.Context(), name, deviceKind, tokenHash)
	if err != nil {
		s.domainError(w, err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, map[string]any{"device": device, "token": token})
}

func requestDeviceKind(r *http.Request, deviceName string) (DeviceKind, error) {
	values := r.Header.Values("X-Ferry-Device-Kind")
	if len(values) == 0 {
		return inferDeviceKind(deviceName), nil
	}
	if len(values) != 1 || values[0] == "" || strings.TrimSpace(values[0]) != values[0] || strings.Contains(values[0], ",") {
		return "", ErrInvalid
	}
	return normalizeDeviceKind(values[0], deviceName)
}

func (s *server) accessSettings(w http.ResponseWriter, r *http.Request) {
	s.accessStatus(w, r)
}

type accessSettingsRequest struct {
	Password strictString
}

func (s *server) updateAccessSettings(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxJSONBody)
	request, err := decodeAccessSettingsRequest(r.Body)
	if err != nil {
		var maxBytesError *http.MaxBytesError
		if errors.As(err, &maxBytesError) {
			writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
			return
		}
		writeError(w, http.StatusBadRequest, "invalid_request", "request body must contain only password")
		return
	}
	password := string(request.Password)
	var verifier *AccessPasswordVerifier
	if password != "" {
		derived, err := newAccessPasswordVerifier(password)
		if err != nil {
			writeError(w, http.StatusBadRequest, "invalid_request", err.Error())
			return
		}
		verifier = &derived
	}
	s.accessMu.Lock()
	err = s.store.SetAccessPasswordForDevice(r.Context(), currentDevice(r).ID, verifier)
	s.accessMu.Unlock()
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]bool{"password_required": verifier != nil})
}

func (s *server) listDevices(w http.ResponseWriter, r *http.Request) {
	devices, err := s.store.ListDevices(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	// Measure last-seen ages on the server's clock, not the viewer's clock.
	writeJSON(w, http.StatusOK, struct {
		Devices    []ListedDevice `json:"devices"`
		ServerTime string         `json:"server_time"`
	}{devices, s.now().UTC().Format(time.RFC3339Nano)})
}

func (s *server) deleteDevice(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("device_id")
	err := s.store.DeleteDevice(r.Context(), currentDevice(r).ID, id)
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "device was not found")
		return
	}
	if errors.Is(err, ErrInvalid) {
		writeError(w, http.StatusConflict, "cannot_revoke_device", "the current or last device cannot be revoked")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *server) listMessages(w http.ResponseWriter, r *http.Request) {
	query, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid message query")
		return
	}
	if query.Has("history") {
		s.listHistory(w, r, query)
		return
	}
	values, liveOnly := query["live_only"]
	if liveOnly && (len(values) != 1 || values[0] != "1") {
		writeError(w, 400, "invalid_request", "live_only must be 1 when supplied")
		return
	}

	after, err := parseNonNegativeInt64(r.URL.Query().Get("after"), 0)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "after must be a non-negative integer")
		return
	}
	limit, err := parseBoundedInt(r.URL.Query().Get("limit"), 100, 1, 200)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "limit must be an integer from 1 to 200")
		return
	}
	afterRetraction, err := parseNonNegativeInt64(r.URL.Query().Get("after_retraction"), 0)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "after_retraction must be a non-negative integer")
		return
	}
	// Opt in explicitly: released clients keep the closed 64 MiB projection.
	editValues, modern := r.URL.Query()["after_edit"]
	var afterEdit int64
	if modern {
		if len(editValues) != 1 || editValues[0] == "" {
			writeError(w, http.StatusBadRequest, "invalid_request", "after_edit must be one non-negative integer")
			return
		}
		afterEdit, err = parseNonNegativeInt64(editValues[0], 0)
		if err != nil {
			writeError(w, http.StatusBadRequest, "invalid_request", "after_edit must be one non-negative integer")
			return
		}
	}
	favoriteValues, includeFavorites := r.URL.Query()["after_favorite"]
	var afterFavorite int64
	if includeFavorites {
		if len(favoriteValues) != 1 || favoriteValues[0] == "" {
			writeError(w, http.StatusBadRequest, "invalid_request", "after_favorite must be one non-negative integer")
			return
		}
		afterFavorite, err = parseNonNegativeInt64(favoriteValues[0], 0)
		if err != nil {
			writeError(w, http.StatusBadRequest, "invalid_request", "after_favorite must be one non-negative integer")
			return
		}
	}
	tagCursor, includeTags := query["after_tag"]
	var afterTag int64
	if includeTags {
		if len(tagCursor) != 1 || tagCursor[0] == "" {
			writeError(w, 400, "invalid_request", "after_tag must be one non-negative integer")
			return
		}
		afterTag, err = parseNonNegativeInt64(tagCursor[0], 0)
		if err != nil {
			writeError(w, 400, "invalid_request", "after_tag must be one non-negative integer")
			return
		}
	}
	// Tags before rows: a row is then at least as new as the tag cursor its page carries,
	// so a client storing the row at that cursor cannot overwrite a newer change.
	var tagChanges []tagChange
	var nextTag int64
	var tagsRevision string
	if includeTags {
		if tagsRevision, err = s.store.currentTagsRevision(r.Context()); err == nil {
			tagChanges, nextTag, err = s.store.tagChanges(r.Context(), afterTag, limit)
		}
		if err != nil {
			s.internalError(w, err)
			return
		}
	}
	var messages any
	var nextCursor int64
	if modern || includeFavorites || includeTags || liveOnly || r.PathValue("timeline_id") != "" || r.Context().Value(integrationContextKey{}) != nil {
		var rows []Message
		rows, nextCursor, err = s.store.listMessagesAfter(r.Context(), after, limit, liveOnly)
		for i := range rows {
			rows[i].IsCurrentDevice = rows[i].SenderDeviceID == currentDevice(r).ID
		}
		messages = rows
	} else {
		messages, nextCursor, err = s.store.listLegacyMessages(r.Context(), currentDevice(r).ID, after, limit)
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	retractedIDs, nextRetractionCursor, err := s.store.ListRetractions(r.Context(), afterRetraction, limit)
	if err != nil {
		s.internalError(w, err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	page := map[string]any{
		"messages":               messages,
		"next_cursor":            nextCursor,
		"retracted_ids":          retractedIDs,
		"next_retraction_cursor": nextRetractionCursor,
	}
	if includeFavorites {
		changes, next, err := s.store.favoriteChanges(r.Context(), afterFavorite, limit)
		if err != nil {
			s.internalError(w, err)
			return
		}
		page["favorite_changes"], page["next_favorite_cursor"] = changes, next
	}
	if includeTags {
		page["tag_changes"], page["next_tag_cursor"], page["tags_revision"] = tagChanges, nextTag, tagsRevision
	}
	if modern {
		edits, nextEditCursor, err := s.store.ListEdits(r.Context(), afterEdit, limit)
		if err != nil {
			s.internalError(w, err)
			return
		}
		for i := range edits {
			edits[i].IsCurrentDevice = edits[i].SenderDeviceID == currentDevice(r).ID
		}
		page["edited_messages"] = edits
		page["next_edit_cursor"] = nextEditCursor
	}
	writeJSON(w, http.StatusOK, page)
}

func (s *server) retractMessage(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("message_id")
	err := s.store.RetractMessage(r.Context(), currentDevice(r).ID, id)
	if errors.Is(err, ErrTimelineNotFound) {
		writeTimelineNotFound(w)
		return
	}
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "message was not found")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]string{"retracted_id": id})
}

func (s *server) createText(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxJSONBody)
	request, err := decodeTextRequest(r.Body)
	if err != nil {
		var maxBytesError *http.MaxBytesError
		if errors.As(err, &maxBytesError) {
			writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
			return
		}
		writeError(w, http.StatusBadRequest, "invalid_request", "request body must contain only text, an optional expires_in from 60 to 31536000 seconds and an optional reply_to message id")
		return
	}
	message, err := s.store.createReplyForDevice(r.Context(), currentDevice(r), string(request.Text), request.ExpiresIn, replyTarget{string(request.ReplyTo), request.ReplyGroup})
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if errors.Is(err, errReplyUnavailable) {
		writeReplyUnavailable(w)
		return
	}
	if err != nil {
		s.domainError(w, err)
		return
	}
	if err := s.withSenderProfile(r.Context(), &message); err != nil {
		s.internalError(w, err)
		return
	}
	message.IsCurrentDevice = true
	writeJSON(w, http.StatusCreated, message)
}

func (s *server) createFile(w http.ResponseWriter, r *http.Request) {
	batch := r.Header.Values("X-Ferry-Batch-ID")
	if len(batch) > 1 || len(batch) == 1 && !validID(batch[0]) {
		writeError(w, 400, "invalid_request", "X-Ferry-Batch-ID must be one 32-character lowercase hexadecimal value")
		return
	}

	expiresIn, err := parseExpiresInHeader(r)
	if err != nil {
		writeError(w, 400, "invalid_request", "X-Ferry-Expires-In must be one decimal integer from 60 to 31536000")
		return
	}
	limit, err := s.store.maxFileBytes(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	if err := setFileDeadlines(w, true, limit+multipartOverhead); err != nil {
		s.internalError(w, err)
		return
	}
	file, err := openUpload(w, r, limit)
	if err != nil {
		s.domainError(w, err)
		return
	}
	// Do not close the multipart Part: Close would drain an oversized file.
	message, err := s.store.createExpiringBatchFile(r.Context(), currentDevice(r), file.FileName(), file.Header.Get("Content-Type"), r.Header.Get("X-Ferry-Batch-ID"), expiresIn, limit, file)
	if errors.Is(err, ErrTimelineNotFound) {
		writeTimelineNotFound(w)
		return
	}
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if err != nil {
		s.domainError(w, err)
		return
	}
	if err := s.withSenderProfile(r.Context(), &message); err != nil {
		s.internalError(w, err)
		return
	}
	message.IsCurrentDevice = true
	writeJSON(w, http.StatusCreated, message)
}

// Give authenticated file transfers the same minimum sustained rate as the
// former 64 MiB / 5 minute budget: 40 minutes up to 512 MiB, and longer for
// a larger file, so a raised maximum file size still fits a slow LAN. Other
// requests keep the server defaults.
const (
	fileTransferTimeout       = 40 * time.Minute
	minTransferBytesPerSecond = (64 << 20) / 300
)

func transferTimeout(size int64) time.Duration {
	return max(fileTransferTimeout, time.Duration(size/minTransferBytesPerSecond)*time.Second)
}

// size is the largest body the transfer may carry.
func setFileDeadlines(w http.ResponseWriter, upload bool, size int64) error {
	deadline := time.Now().Add(transferTimeout(size))
	controller := http.NewResponseController(w)
	if upload {
		if err := controller.SetReadDeadline(deadline); err != nil && !errors.Is(err, http.ErrNotSupported) {
			return err
		}
		// WriteTimeout runs while reading the request too. Leave time after
		// the final byte to sync the blob, insert the row and send the reply.
		deadline = deadline.Add(time.Minute)
	}
	if err := controller.SetWriteDeadline(deadline); !errors.Is(err, http.ErrNotSupported) {
		return err
	}
	return nil
}

func (s *server) downloadFile(w http.ResponseWriter, r *http.Request) {
	s.serveFile(w, r, r.PathValue("message_id"), false)
}

func (s *server) previewFile(w http.ResponseWriter, r *http.Request) {
	mediaType, file, err := s.store.openPreview(r.Context(), r.PathValue("message_id"), s.now)
	if err != nil {
		s.fileError(w, err)
		return
	}
	defer file.Close()
	w.Header().Set("Content-Type", mediaType)
	http.ServeContent(w, r, "", time.Time{}, file)
}

// serveFile reports a complete download body, never playback or a HEAD probe.
func (s *server) serveFile(w http.ResponseWriter, r *http.Request, messageID string, playback bool) bool {
	message, file, err := s.store.OpenFile(r.Context(), messageID)
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "file message was not found")
		return false
	}
	if err != nil {
		s.internalError(w, err)
		return false
	}
	defer file.Close()
	if err := setFileDeadlines(w, false, message.File.Size); err != nil {
		s.internalError(w, err)
		return false
	}

	mediaType := message.File.MediaType
	if playback {
		mediaType = playbackMediaType(message.File)
		if mediaType == "" {
			writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "playback is not supported for this file")
			return false
		}
	}
	w.Header().Set("Content-Type", mediaType)
	disposition := mime.FormatMediaType("attachment", map[string]string{"filename": message.File.Name})
	w.Header().Set("Content-Disposition", disposition)
	if playback {
		http.ServeContent(playbackWriter{w}, r, message.File.Name, time.Time{}, file)
		return false
	}
	w.Header().Set("Content-Length", strconv.FormatInt(message.File.Size, 10))
	w.WriteHeader(http.StatusOK)
	if r.Method == http.MethodHead {
		return false
	}
	n, err := io.Copy(w, file)
	if err != nil {
		s.logger.Printf("stream file %s: %v", message.ID, err)
	}
	return err == nil && n == message.File.Size
}

func (s *server) fileError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, context.Canceled), errors.Is(err, context.DeadlineExceeded):
		return
	case errors.Is(err, ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "file message was not found")
	default:
		s.internalError(w, err)
	}
}

func (s *server) domainError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, ErrTimelineNotFound):
		writeTimelineNotFound(w)
	case errors.Is(err, ErrTooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", err.Error())
	case errors.Is(err, ErrInvalid):
		writeError(w, http.StatusBadRequest, "invalid_request", err.Error())
	default:
		s.internalError(w, err)
	}
}

func (s *server) internalError(w http.ResponseWriter, err error) {
	s.logger.Printf("request failed: %v", err)
	writeError(w, http.StatusInternalServerError, "internal_error", "the server could not complete the request")
}

func parseBoundedInt(value string, fallback, minimum, maximum int) (int, error) {
	if value == "" {
		return fallback, nil
	}
	parsed, err := strconv.Atoi(value)
	if err != nil || parsed < minimum || parsed > maximum {
		return 0, fmt.Errorf("integer is outside bounds")
	}
	return parsed, nil
}

func parseNonNegativeInt64(value string, fallback int64) (int64, error) {
	if value == "" {
		return fallback, nil
	}
	parsed, err := strconv.ParseInt(value, 10, 64)
	if err != nil || parsed < 0 {
		return 0, fmt.Errorf("integer is outside bounds")
	}
	return parsed, nil
}

func hasMediaType(value, expected string) bool {
	mediaType, _, err := mime.ParseMediaType(value)
	return err == nil && mediaType == expected
}

type textRequest struct {
	Text      strictString
	ExpiresIn int64
	ReplyTo   strictString
	// Quote the whole send of the reply_to file, not that file alone.
	ReplyGroup bool
}

func decodeTextRequest(source io.Reader) (textRequest, error) {
	var request textRequest
	err := decodeStrictObjectOptional(source, map[string]func(*json.Decoder) error{
		"text":       func(decoder *json.Decoder) error { return decoder.Decode(&request.Text) },
		"expires_in": func(decoder *json.Decoder) error { return decodeExpiresIn(decoder, &request.ExpiresIn) },
		"reply_to": func(decoder *json.Decoder) error {
			if err := decoder.Decode(&request.ReplyTo); err != nil {
				return err
			}
			if !validID(string(request.ReplyTo)) {
				return fmt.Errorf("reply_to must be a message id")
			}
			return nil
		},
		"reply_to_group": func(decoder *json.Decoder) error { return decodeReplyGroup(decoder, &request.ReplyGroup) },
	}, map[string]bool{"expires_in": true, "reply_to": true, "reply_to_group": true})
	if err == nil && request.ReplyGroup && request.ReplyTo == "" {
		err = fmt.Errorf("reply_to_group needs reply_to")
	}
	return request, err
}

func decodeAccessJoinRequest(source io.Reader) (accessJoinRequest, error) {
	var request accessJoinRequest
	err := decodeStrictObject(source, map[string]func(*json.Decoder) error{
		"device_name": func(decoder *json.Decoder) error { return decoder.Decode(&request.DeviceName) },
		"password":    func(decoder *json.Decoder) error { return decoder.Decode(&request.Password) },
	})
	return request, err
}

func decodeAccessSettingsRequest(source io.Reader) (accessSettingsRequest, error) {
	var request accessSettingsRequest
	err := decodeStrictObject(source, map[string]func(*json.Decoder) error{
		"password": func(decoder *json.Decoder) error { return decoder.Decode(&request.Password) },
	})
	return request, err
}

func decodeStrictObject(source io.Reader, fields map[string]func(*json.Decoder) error) error {
	return decodeStrictObjectOptional(source, fields, nil)
}

// Every field is required unless listed in optional; unknown and duplicate fields are rejected.
func decodeStrictObjectOptional(source io.Reader, fields map[string]func(*json.Decoder) error, optional map[string]bool) error {
	decoder := json.NewDecoder(source)
	opening, err := decoder.Token()
	if err != nil {
		return err
	}
	if opening != json.Delim('{') {
		return fmt.Errorf("request must be a JSON object")
	}
	seen := make(map[string]bool, len(fields))
	for decoder.More() {
		token, err := decoder.Token()
		if err != nil {
			return err
		}
		key, ok := token.(string)
		if !ok || seen[key] {
			return fmt.Errorf("request contains a duplicate field")
		}
		seen[key] = true
		decode, exists := fields[key]
		if !exists {
			return fmt.Errorf("request contains unknown field %q", key)
		}
		if err := decode(decoder); err != nil {
			return err
		}
	}
	closing, err := decoder.Token()
	if err != nil {
		return err
	}
	required := 0
	for key := range seen {
		if !optional[key] {
			required++
		}
	}
	if closing != json.Delim('}') || required != len(fields)-len(optional) {
		return fmt.Errorf("request does not contain the exact required fields")
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		if err == nil {
			return fmt.Errorf("multiple JSON values")
		}
		return err
	}
	return nil
}

type strictString string

func (s *strictString) UnmarshalJSON(data []byte) error {
	if !validJSONStringEncoding(data) {
		return fmt.Errorf("JSON string contains invalid Unicode")
	}
	var value string
	if err := json.Unmarshal(data, &value); err != nil {
		return err
	}
	*s = strictString(value)
	return nil
}

func validJSONStringEncoding(data []byte) bool {
	if len(data) < 2 || data[0] != '"' || data[len(data)-1] != '"' {
		return false
	}
	for index := 1; index < len(data)-1; {
		if data[index] != '\\' {
			_, size := utf8.DecodeRune(data[index : len(data)-1])
			if size == 1 && data[index] >= utf8.RuneSelf {
				return false
			}
			index += size
			continue
		}
		if index+1 >= len(data)-1 || data[index+1] != 'u' {
			index += 2
			continue
		}
		code, ok := parseHex4(data, index+2)
		if !ok || code >= 0xdc00 && code <= 0xdfff {
			return false
		}
		if code >= 0xd800 && code <= 0xdbff {
			low, paired := parseHex4(data, index+8)
			if index+7 >= len(data)-1 || data[index+6] != '\\' || data[index+7] != 'u' || !paired || low < 0xdc00 || low > 0xdfff {
				return false
			}
			index += 12
			continue
		}
		index += 6
	}
	return true
}

func parseHex4(data []byte, start int) (uint64, bool) {
	if start+4 > len(data)-1 {
		return 0, false
	}
	value, err := strconv.ParseUint(string(data[start:start+4]), 16, 16)
	return value, err == nil
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(value); err != nil {
		log.Printf("encode response: %v", err)
	}
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{
		"error": map[string]string{
			"code":    code,
			"message": strings.TrimSpace(message),
		},
	})
}
