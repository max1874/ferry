package ferry

import (
	"fmt"
	"reflect"
	"testing"
)

func TestManagedTimelineCatalogVisibilityIsNotAnACL(t *testing.T) {
	h, s := newRawTestApp(t, false)
	owner, peer := catalogJoin(t, h), catalogJoin(t, h)
	s.aiOperators = map[string]bool{owner.Device.ID: true}
	ordinary := catalogCreate(t, h, owner.Token, "Agent")
	checkCatalog := func(token, visibleManagedID string) {
		t.Helper()
		// Check the wire shape too: neither ordinary rows nor Default gain a
		// protected field, even when the ordinary display name is exactly Agent.
		want := []map[string]any{{"id": defaultTimelineID, "name": "Default"}, {"id": ordinary.ID, "name": "Agent"}}
		if visibleManagedID != "" {
			want = append(want, map[string]any{"id": visibleManagedID, "name": "Agent (2)", "protected": true})
		}
		var got struct{ Timelines []map[string]any }
		decodeResponse(t, aiTestCall(t, h, token, "GET", catalogPath, "", 200), &got)
		if !reflect.DeepEqual(got.Timelines, want) {
			t.Fatalf("catalog = %v, want %v", got.Timelines, want)
		}
	}
	checkCatalog(peer.Token, "") // not yet bound
	on := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	checkCatalog(peer.Token, on.TimelineID)
	bridge := aiTestIssue(t, h, owner.Token, on.TimelineID, 201)
	msg, err := s.CreateText(withTimeline(t.Context(), on.TimelineID), "Mac", "before disable")
	if err != nil {
		t.Fatal(err)
	}
	detail := catalogGetDetail(t, h, peer.Token, on.TimelineID, true)
	checkHistory := func(token string) {
		t.Helper()
		var page historyPage
		decodeResponse(t, aiTestCall(t, h, token, "GET", catalogPath+"/"+on.TimelineID+"/messages?history=timeline", "", 200), &page)
		if len(page.Messages) != 1 || page.Messages[0].ID != msg.ID || page.Messages[0].Text == nil || *page.Messages[0].Text != "before disable" {
			t.Fatal("existing history is not readable by ID")
		}
		if got := catalogGetDetail(t, h, token, on.TimelineID, true); got != detail {
			t.Fatalf("toggling AI changed catalog detail: %+v, want %+v", got, detail)
		}
	}
	off := aiTestToggle(t, h, owner.Token, on.Revision, false, 200)
	checkCatalog(peer.Token, "")
	checkHistory(peer.Token)
	for _, scope := range []string{"read", "read_write"} {
		generic, err := s.createIntegration(t.Context(), peer.Device.ID, scope, scope)
		if err != nil {
			t.Fatal(err)
		}
		checkCatalog(generic.Token, "")
		checkHistory(generic.Token)
	}
	poll := fmt.Sprintf(`{"client_id":%q,"busy":false}`, oldFileID)
	aiTestCall(t, h, bridge.Token, "POST", "/api/v1/ai/claim", poll, 409)
	back := aiTestToggle(t, h, owner.Token, off.Revision, true, 200)
	if back.TimelineID != on.TimelineID {
		t.Fatalf("re-enabled with a new ID: %+v", back)
	}
	checkCatalog(peer.Token, on.TimelineID)
	checkHistory(peer.Token)
	aiTestCall(t, h, bridge.Token, "POST", "/api/v1/ai/claim", poll, 200)
}

func TestManagedTimelineRejectsIdentityChangesButAllowsClear(t *testing.T) {
	h, s := newRawTestApp(t, false)
	owner, peer := catalogJoin(t, h), catalogJoin(t, h)
	s.aiOperators = map[string]bool{owner.Device.ID: true}
	on := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	// A server upgraded from a version that allowed renames may already
	// have both a renamed binding and an ordinary row named Agent.
	if _, err := s.db.Exec(`UPDATE timelines SET name='Assistant' WHERE id=?`, on.TimelineID); err != nil {
		t.Fatal(err)
	}
	ordinary := catalogCreate(t, h, owner.Token, "Agent")
	otherFile := catalogFile(t, s, owner.Device, ordinary.ID, "ordinary history")
	other := catalogGet(t, h, owner.Token, ordinary.ID)
	path := catalogPath + "/" + on.TimelineID
	stale := catalogGetDetail(t, h, owner.Token, on.TimelineID, true)
	file := catalogFile(t, s, owner.Device, on.TimelineID, "managed history")
	aiTestCall(t, h, peer.Token, "PUT", path+"/messages/"+file.ID+"/favorite", `{"favorite":true}`, 200)
	live := catalogGetDetail(t, h, owner.Token, on.TimelineID, true)
	checkDenied := func(state localAIStatus) {
		t.Helper()
		for _, op := range []struct{ method, body string }{
			{"DELETE", catalogPhrase("Delete timeline", live.Revision)}, {"DELETE", catalogPhrase("Delete timeline", stale.Revision)},
			{"PATCH", `{"expected_name":"Assistant","name":"New"}`}, {"PATCH", `{"expected_name":"Agent","name":"New"}`},
			{"PATCH", `{"expected_name":"Assistant","name":"Assistant"}`},
		} {
			w := aiTestCall(t, h, peer.Token, op.method, path, op.body, 409)
			if code := errorCode(t, w); code != "timeline_protected" {
				t.Fatalf("%s (enabled=%t): got %q", op.method, state.Enabled, code)
			}
		}
		if got := catalogGetDetail(t, h, peer.Token, on.TimelineID, true); got != live {
			t.Fatalf("denied mutation changed catalog detail: %+v, want %+v", got, live)
		}
		if got := aiTestStatus(t, h, owner.Token); got.TimelineID != state.TimelineID || got.Enabled != state.Enabled || got.Revision != state.Revision {
			t.Fatalf("denied mutation changed AI binding: %+v", got)
		}
		catalogDBCount(t, s, 0, `SELECT count(*) FROM retractions WHERE timeline_id=?`, on.TimelineID)
		catalogBlob(t, s, file.ID, "managed history")
	}
	checkDenied(on)
	off := aiTestToggle(t, h, owner.Token, on.Revision, false, 200)
	checkDenied(off)
	aiTestCall(t, h, peer.Token, "POST", path+"/clear", catalogPhrase("Delete all", stale.Revision), 409)
	aiTestCall(t, h, peer.Token, "POST", path+"/clear", catalogPhrase("Delete all", live.Revision), 200)
	cleared := catalogGetDetail(t, h, peer.Token, on.TimelineID, true)
	after := aiTestStatus(t, h, owner.Token)
	if cleared.MessageCount != 0 || cleared.Revision == live.Revision || after.Enabled || after.TimelineID != on.TimelineID || after.Revision == off.Revision {
		t.Fatalf("clear failed to preserve and fence disabled binding: %+v, %+v", cleared, after)
	}
	catalogBlob(t, s, file.ID, "")
	catalogDBCount(t, s, 0, `SELECT count(*) FROM message_favorites WHERE message_id=?`, file.ID)
	catalogDBCount(t, s, 1, `SELECT count(*) FROM retractions WHERE timeline_id=? AND message_id=? AND sequence IS NOT NULL`, on.TimelineID, file.ID)
	catalogBlob(t, s, otherFile.ID, "ordinary history")
	if got := catalogGet(t, h, peer.Token, ordinary.ID); got != other {
		t.Fatalf("clear touched ordinary Agent: %+v", got)
	}
	otherPath := catalogPath + "/" + ordinary.ID
	aiTestCall(t, h, peer.Token, "PATCH", otherPath, `{"expected_name":"Agent","name":"Notes"}`, 200)
	aiTestCall(t, h, peer.Token, "DELETE", otherPath, catalogPhrase("Delete timeline", catalogGet(t, h, peer.Token, ordinary.ID).Revision), 200)
	if got := aiTestStatus(t, h, owner.Token); got.Revision != after.Revision || got.TimelineID != on.TimelineID {
		t.Fatal("ordinary rename/remove changed the binding")
	}
}
