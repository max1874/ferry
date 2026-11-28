package ferry

import "net/http"

// Registering a protected endpoint normally admits only joined devices. Content
// handlers opt into delegation alongside their method and ServeMux pattern.
// Check the router's actual match, not raw URL prefixes or HTTP verbs alone.
type protectedAPI struct {
	*http.ServeMux
	grants map[string]integrationGrant
}

type integrationGrant uint8

const (
	deviceOnly integrationGrant = iota
	readContent
	writeContent
	connectorOnly
)

func newProtectedAPI() *protectedAPI {
	return &protectedAPI{ServeMux: http.NewServeMux(), grants: make(map[string]integrationGrant)}
}

func (api *protectedAPI) route(pattern string, grant integrationGrant, handle http.HandlerFunc) {
	api.HandleFunc(pattern, handle)
	if grant != deviceOnly {
		api.grants[pattern] = grant
	}
}

func (api *protectedAPI) allowsDevice(r *http.Request) bool {
	_, pattern := api.Handler(r)
	return api.grants[pattern] != connectorOnly
}

func (api *protectedAPI) allowsIntegration(r *http.Request, scope string) bool {
	_, pattern := api.Handler(r)
	switch api.grants[pattern] {
	case connectorOnly:
		return scope == aiBridgeScope
	case readContent:
		return scope == "read" || scope == "read_write"
	case writeContent:
		return scope == "read_write"
	default:
		return false
	}
}
