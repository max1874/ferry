package ferry

import (
	"net/http/httptest"
	"strings"
	"testing"
)

// Exercise the actual HTTP dispatch for both credential types. In particular,
// GET is not synonymous with a read grant: device and security metadata stay private.
func TestIntegrationPermissionsAndContentJourney(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinEditDevice(t, h, "Integration owner")
	other := joinEditDevice(t, h, "Other device")
	const root = "/api/v1"
	const panel = root + "/settings/integrations"
	call := func(token, method, path, body string, want int) *httptest.ResponseRecorder {
		t.Helper()
		w := authenticatedRequest(t, h, method, path, body, token)
		if w.Code != want || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("%s %s = %d, want %d with no-store", method, path, w.Code, want)
		}
		return w
	}
	for _, credential := range []string{"", "not-a-credential", integrationTokenPrefix + strings.Repeat("A", 43)} {
		call(credential, "GET", root+"/messages", "", 401)
		call(credential, "POST", panel, `{"name":"not issued"}`, 401)
	}
	type issued struct{ ID, Token, Scope string }
	var reader, writer issued
	decodeResponse(t, call(owner.Token, "POST", panel, `{"name":"Backup"}`, 201), &reader)
	decodeResponse(t, call(owner.Token, "POST", panel, `{"name":"Writer","scope":"read_write"}`, 201), &writer)
	if reader.Scope != "read" || writer.Scope != "read_write" || reader.Token == writer.Token {
		t.Fatal("unexpected integration credentials or scopes")
	}
	named := catalogCreate(t, h, owner.Token, "Notebook")
	call(reader.Token, "GET", catalogPath, "", 200)
	call(reader.Token, "GET", catalogPath+"/"+named.ID, "", 200)
	for _, scope := range []string{"default", named.ID} {
		base := root
		if scope != "default" {
			base = catalogPath + "/" + scope
		}
		const text = "shared sample"
		var msg Message
		decodeResponse(t, call(writer.Token, "POST", base+"/messages/text", `{"text":"shared sample"}`, 201), &msg)
		assertBodyContains(t, call(reader.Token, "GET", base+"/messages", "", 200), msg.ID)
		assertBodyContains(t, call(reader.Token, "GET", base+"/search?q=sample", "", 200), msg.ID)
		assertBodyContains(t, call(reader.Token, "GET", base+"/export", "", 200), text)
		file := catalogFile(t, store, owner.Device, scope, "file bytes")
		if call(reader.Token, "GET", base+"/files/"+file.ID, "", 200).Body.String() != "file bytes" {
			t.Fatal("read token did not receive the original file")
		}
		item := base + "/messages/" + msg.ID
		for _, op := range []struct{ method, path, body string }{
			{"POST", base + "/messages/text", `{"text":"not published"}`}, {"POST", base + "/messages/file", ""},
			{"PUT", item + "/favorite", `{"favorite":true}`}, {"PUT", item + "/text", `{"text":"not published","expected_edit_sequence":0}`},
			{"DELETE", item, ""},
		} {
			call(reader.Token, op.method, op.path, op.body, 403)
		}
		for _, path := range []string{base + "/export/zip-link", base + "/export/group-zip-link", base + "/files/" + file.ID + "/link", item + "/link-preview"} {
			call(writer.Token, "POST", path, "", 403)
		}
		call(writer.Token, "PUT", item+"/text", `{"text":"updated sample","expected_edit_sequence":0}`, 200)
		call(writer.Token, "PUT", item+"/favorite", `{"favorite":true}`, 200)
		call(writer.Token, "DELETE", item, "", 200)
	}
	for _, op := range []struct{ method, path string }{
		{"GET", root + "/session"}, {"GET", root + "/devices"}, {"DELETE", root + "/devices/" + other.Device.ID},
		{"GET", root + "/settings/access"}, {"PUT", root + "/settings/access"}, {"GET", panel}, {"POST", panel},
		{"POST", panel + "/" + reader.ID + "/regenerate"}, {"DELETE", panel + "/" + reader.ID},
		{"POST", catalogPath}, {"POST", catalogPath + "/" + named.ID + "/clear"}, {"DELETE", catalogPath + "/" + named.ID},
		{"GET", root + "/downloads/example/status"},
	} {
		call(writer.Token, op.method, op.path, "", 403)
	}
	var fresh issued
	decodeResponse(t, call(owner.Token, "POST", panel+"/"+reader.ID+"/regenerate", "", 200), &fresh)
	call(reader.Token, "GET", root+"/export", "", 401)
	call(fresh.Token, "GET", root+"/export", "", 200)
	call(owner.Token, "DELETE", panel+"/"+fresh.ID, "", 204)
	call(fresh.Token, "GET", root+"/export", "", 401)
	call(writer.Token, "GET", root+"/export", "", 200)
	call(other.Token, "DELETE", root+"/devices/"+owner.Device.ID, "", 204)
	call(writer.Token, "GET", root+"/export", "", 401)
	call(owner.Token, "GET", panel, "", 401)
	call(other.Token, "GET", root+"/session", "", 200)
}
