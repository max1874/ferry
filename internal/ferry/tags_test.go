package ferry

import (
	"encoding/json"
	"fmt"
	"slices"
	"strings"
	"testing"
)

const tagsPath = "/api/v1/tags"

func (a *lifecycleApp) createTag(body string) tagEntry {
	a.t.Helper()
	var tag tagEntry
	decodeResponse(a.t, a.call("POST", tagsPath, body, 201), &tag)
	if !validID(tag.ID) || tag.Count != 0 {
		a.t.Fatalf("created tag %+v", tag)
	}
	return tag
}

type tagCatalog struct {
	Revision string     `json:"revision"`
	Tags     []tagEntry `json:"tags"`
}

func (a *lifecycleApp) catalog() tagCatalog {
	a.t.Helper()
	w := a.call("GET", tagsPath, "", 200)
	assertJSONKeys(a.t, w.Body.Bytes(), "tag catalog", []string{"revision", "tags"})
	var c tagCatalog
	decodeResponse(a.t, w, &c)
	if !validID(c.Revision) || c.Tags == nil {
		a.t.Fatalf("invalid catalog %+v", c)
	}
	return c
}

func (a *lifecycleApp) catalogTag(id string) tagEntry {
	a.t.Helper()
	for _, tag := range a.catalog().Tags {
		if tag.ID == id {
			return tag
		}
	}
	a.t.Fatalf("tag %s not listed", id)
	return tagEntry{}
}

func tagBody(ids, add, remove []string) string {
	body := map[string][]string{"message_ids": ids}
	if add != nil {
		body["add"] = add
	}
	if remove != nil {
		body["remove"] = remove
	}
	raw, _ := json.Marshal(body)
	return string(raw)
}

func (a *lifecycleApp) tag(base string, ids, add, remove []string) []tagChange {
	a.t.Helper()
	var reply struct{ Changes []tagChange }
	w := a.call("POST", base+"/messages/tags", tagBody(ids, add, remove), 200)
	assertJSONKeys(a.t, w.Body.Bytes(), "tag assignment", []string{"changes"})
	decodeResponse(a.t, w, &reply)
	if len(reply.Changes) != len(ids) {
		a.t.Fatalf("assignment changes %+v for %v", reply.Changes, ids)
	}
	for i, change := range reply.Changes {
		if change.ID != ids[i] || change.Tags == nil || !slices.IsSorted(change.Tags) {
			a.t.Fatalf("assignment change %+v", change)
		}
	}
	return reply.Changes
}

type tagPage struct {
	Messages []Message   `json:"messages"`
	Changes  []tagChange `json:"tag_changes"`
	Next     int64       `json:"next_tag_cursor"`
	Revision string      `json:"tags_revision"`
}

func (a *lifecycleApp) tagStream(base string, after int64, limit int) tagPage {
	a.t.Helper()
	var page tagPage
	decodeResponse(a.t, a.call("GET", fmt.Sprintf("%s/messages?after=1000000&after_tag=%d&limit=%d", base, after, limit), "", 200), &page)
	if page.Changes == nil || !validID(page.Revision) {
		a.t.Fatalf("invalid tag page %+v", page)
	}
	return page
}

func (a *lifecycleApp) usage(id string) tagUsage {
	a.t.Helper()
	var u tagUsage
	w := a.call("GET", tagsPath+"/"+id+"/usage", "", 200)
	assertJSONKeys(a.t, w.Body.Bytes(), "usage", []string{"total", "timelines"})
	decodeResponse(a.t, w, &u)
	return u
}

func (a *lifecycleApp) patchTag(id, revision, fields string, want int) (tagEntry, int64) {
	a.t.Helper()
	var reply struct {
		Tag     tagEntry
		Removed int64
	}
	w := a.call("PATCH", tagsPath+"/"+id, fmt.Sprintf(`{"expected_revision":%q%s}`, revision, fields), want)
	if want == 200 {
		assertJSONKeys(a.t, w.Body.Bytes(), "patch", []string{"tag", "removed"})
		decodeResponse(a.t, w, &reply)
	}
	return reply.Tag, reply.Removed
}

func localTagBody(name, color, timeline string) string {
	return fmt.Sprintf(`{"name":%q,"color":%q,"scope":"timeline","timeline_id":%q}`, name, color, timeline)
}

func TestTagCatalogRules(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Projects")
	other := catalogCreate(t, a.h, a.dev.Token, "Other")
	empty := a.catalog()
	if len(empty.Tags) != 0 {
		t.Fatalf("new server has tags: %+v", empty)
	}
	w := a.call("POST", tagsPath, `{"name":"  Work  ","color":"blue","scope":"all"}`, 201)
	assertJSONKeys(t, w.Body.Bytes(), "global tag", []string{"id", "name", "color", "scope", "count"})
	var work tagEntry
	decodeResponse(t, w, &work)
	if work.Name != "Work" || work.Color != "blue" || work.Scope != "all" || work.TimelineID != "" {
		t.Fatalf("created %+v", work)
	}
	w = a.call("POST", tagsPath, localTagBody("Draft", "pink", named.ID), 201)
	assertJSONKeys(t, w.Body.Bytes(), "local tag", []string{"id", "name", "color", "scope", "timeline_id", "count"})
	var draft tagEntry
	decodeResponse(t, w, &draft)
	if draft.Scope != "timeline" || draft.TimelineID != named.ID || draft.Name != "Draft" {
		t.Fatalf("local tag = %+v", draft)
	}
	inDefault := a.createTag(localTagBody("Inbox", "gray", defaultTimelineID))
	if inDefault.TimelineID != defaultTimelineID {
		t.Fatalf("Default local tag = %+v", inDefault)
	}
	// Local names are per timeline: the same name may be local elsewhere.
	elsewhere := a.createTag(localTagBody("DRAFT", "red", other.ID))
	a.createTag(`{"name":"` + strings.Repeat("é", 32) + `","color":"teal","scope":"all"}`)
	a.createTag(`{"name":"ΣΑΣ","color":"green","scope":"all"}`)
	for _, body := range []string{
		`{"color":"blue","scope":"all"}`, `{"name":"x","scope":"all"}`, `{"name":"x","color":"blue"}`,
		`{"name":"x","color":"black","scope":"all"}`, `{"name":"x","color":"Blue","scope":"all"}`, `{"name":"x","color":"blue","scope":"some"}`,
		`{"name":"x","color":"blue","scope":"list","timelines":[]}`, `{"name":"x","color":"blue","scope":"list"}`,
		`{"name":"x","color":"blue","scope":"timeline"}`, `{"name":"x","color":"blue","scope":"all","timeline_id":"default"}`,
		`{"name":"x","color":"blue","scope":"timeline","timeline_id":null}`, `{"name":"x","color":"blue","scope":"timeline","timeline_id":"Default"}`,
		`{"name":"x","color":"blue","scope":"timeline","timeline_id":["default"]}`, `{"name":"x","color":"blue","scope":"timeline","timeline_id":""}`,
		`{"name":"x","color":"blue","scope":"all","timelines":[]}`,
		`{"name":"","color":"blue","scope":"all"}`, `{"name":"   ","color":"blue","scope":"all"}`,
		`{"name":"` + strings.Repeat("é", 33) + `","color":"blue","scope":"all"}`, `{"name":"a\u0007b","color":"blue","scope":"all"}`,
		`{"name":"\nwork","color":"blue","scope":"all"}`, `{"name":null,"color":"blue","scope":"all"}`, `{"name":7,"color":"blue","scope":"all"}`,
		`{"name":"\ud800","color":"blue","scope":"all"}`, `{"name":"x","color":"blue","scope":"all","id":"x"}`,
		`{"name":"x","name":"y","color":"blue","scope":"all"}`, `[]`, `{"name":"x","color":"blue","scope":"all"}{}`,
	} {
		a.callCode("POST", tagsPath, body, 400, "invalid_request")
	}
	// A global name clashes with any name anywhere; a local name with the
	// global names and the other local names of its timeline.
	for _, name := range []string{"WORK", " work", "wOrK", "σας", "ΣΑς", "draft", "Inbox"} {
		a.callCode("POST", tagsPath, fmt.Sprintf(`{"name":%q,"color":"red","scope":"all"}`, name), 409, "tag_name_taken")
	}
	for _, c := range []struct{ name, timeline string }{{"work", named.ID}, {"WORK", defaultTimelineID}, {"draft", named.ID}, {"Draft", other.ID}, {"inbox", defaultTimelineID}} {
		a.callCode("POST", tagsPath, localTagBody(c.name, "red", c.timeline), 409, "tag_name_taken")
	}
	a.callCode("POST", tagsPath, localTagBody("Lost", "red", strings.Repeat("f", 32)), 404, "timeline_not_found")
	if r := authenticatedRequest(t, a.h, "POST", tagsPath, "", a.dev.Token); r.Code != 415 {
		t.Fatalf("missing JSON content type = %d", r.Code)
	}
	a.call("POST", tagsPath, `{"name":"`+strings.Repeat("a", 5000)+`","color":"red","scope":"all"}`, 413)
	if got := a.catalog(); len(got.Tags) != 6 {
		t.Fatalf("a rejected request changed the catalog: %+v", got)
	}
	a.count(1, `SELECT COUNT(*) FROM tags WHERE id=? AND timeline_id=?`, elsewhere.ID, other.ID)
	a.count(1, `SELECT COUNT(*) FROM tags WHERE id=? AND timeline_id IS NULL`, work.ID)
	revision := a.catalog().Revision
	if revision == empty.Revision {
		t.Fatal("catalog writes kept the revision")
	}
	// The limit counts global and local tags together.
	for i := len(a.catalog().Tags); i < maxTags; i++ {
		a.createTag(localTagBody(fmt.Sprintf("Tag %02d", i), "yellow", other.ID))
	}
	a.callCode("POST", tagsPath, `{"name":"One too many","color":"red","scope":"all"}`, 409, "tag_limit")
	a.callCode("POST", tagsPath, localTagBody("One too many", "red", named.ID), 409, "tag_limit")
	tags := a.catalog().Tags
	if len(tags) != maxTags || !slices.IsSortedFunc(tags, func(x, y tagEntry) int { return strings.Compare(searchFold(x.Name), searchFold(y.Name)) }) {
		t.Fatalf("catalog is not the %d tags sorted by name", maxTags)
	}
}

func TestTagPatchSharingAndDelete(t *testing.T) {
	a := newLifecycleApp(t)
	alpha, beta := catalogCreate(t, a.h, a.dev.Token, "Alpha"), catalogCreate(t, a.h, a.dev.Token, "Beta")
	work := a.createTag(`{"name":"Work","color":"blue","scope":"all"}`)
	other := a.createTag(`{"name":"Other","color":"red","scope":"all"}`)
	d1 := a.send(scopeBase(defaultTimelineID), `{"text":"default"}`)
	a1, a2 := a.send(scopeBase(alpha.ID), `{"text":"alpha one"}`), a.send(scopeBase(alpha.ID), `{"text":"alpha two"}`)
	b1 := a.send(scopeBase(beta.ID), `{"text":"beta"}`)
	a.tag(scopeBase(defaultTimelineID), []string{d1.ID}, []string{work.ID, other.ID}, nil)
	a.tag(scopeBase(alpha.ID), []string{a1.ID, a2.ID}, []string{work.ID}, nil)
	a.tag(scopeBase(beta.ID), []string{b1.ID}, []string{work.ID}, nil)
	if u := a.usage(work.ID); u.Total != 4 || len(u.Timelines) != 3 || u.Timelines["default"] != 1 || u.Timelines[alpha.ID] != 2 || u.Timelines[beta.ID] != 1 {
		t.Fatalf("usage = %+v", u)
	}
	if got := a.catalogTag(work.ID); got.Count != 4 {
		t.Fatalf("catalog count = %+v", got)
	}
	start := a.catalog().Revision
	betaCursor := a.tagStream(scopeBase(beta.ID), 0, 100).Next
	defaultCursor := a.tagStream(scopeBase(defaultTimelineID), 0, 100).Next
	alphaCursor := a.tagStream(scopeBase(alpha.ID), 0, 100).Next

	// Stale or malformed requests change nothing.
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":"%s","scope":"timeline","timeline_id":%q}`, strings.Repeat("0", 32), alpha.ID), 409, "tags_changed")
	a.callCode("DELETE", tagsPath+"/"+work.ID, `{"expected_revision":"`+strings.Repeat("0", 32)+`"}`, 409, "tags_changed")
	for _, body := range []string{`{}`, `{"expected_revision":""}`, `{"expected_revision":"x","name":"y"}`, `{"expected_revision":null}`,
		fmt.Sprintf(`{"expected_revision":%q,"color":"black"}`, start), fmt.Sprintf(`{"expected_revision":%q,"scope":"list"}`, start),
		fmt.Sprintf(`{"expected_revision":%q,"scope":"timeline"}`, start), fmt.Sprintf(`{"expected_revision":%q,"timeline_id":%q}`, start, alpha.ID),
		fmt.Sprintf(`{"expected_revision":%q,"scope":"all","timeline_id":%q}`, start, alpha.ID),
		fmt.Sprintf(`{"expected_revision":%q,"scope":"timeline","timeline_id":"Default"}`, start),
		fmt.Sprintf(`{"expected_revision":%q,"scope":"timeline","timelines":[%q]}`, start, alpha.ID),
		fmt.Sprintf(`{"expected_revision":%q,"name":"x","name":"y"}`, start), fmt.Sprintf(`{"expected_revision":%q,"count":1}`, start)} {
		a.callCode("PATCH", tagsPath+"/"+work.ID, body, 400, "invalid_request")
	}
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q,"scope":"timeline","timeline_id":%q}`, start, strings.Repeat("f", 32)), 404, "timeline_not_found")
	a.callCode("PATCH", tagsPath+"/"+strings.Repeat("a", 32), fmt.Sprintf(`{"expected_revision":%q,"name":"x"}`, start), 404, "not_found")
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q,"name":"other"}`, start), 409, "tag_name_taken")
	if a.catalog().Revision != start || a.usage(work.ID).Total != 4 {
		t.Fatal("a rejected patch changed the catalog")
	}
	// A no-op keeps the revision; a case-only rename is a change.
	if tag, removed := a.patchTag(work.ID, start, `,"name":"Work","color":"blue","scope":"all"`, 200); removed != 0 || tag.Count != 4 || a.catalog().Revision != start {
		t.Fatalf("no-op patch: %+v %d", tag, removed)
	}
	renamed, _ := a.patchTag(work.ID, start, `,"name":"work"`, 200)
	revision := a.catalog().Revision
	if renamed.Name != "work" || revision == start {
		t.Fatalf("case-only rename: %+v", renamed)
	}

	// Sharing off in alpha: the Default and beta assignments go, alpha's stay.
	local, removed := a.patchTag(work.ID, revision, fmt.Sprintf(`,"scope":"timeline","timeline_id":%q`, alpha.ID), 200)
	if removed != 2 || local.Scope != "timeline" || local.TimelineID != alpha.ID || local.Count != 2 {
		t.Fatalf("sharing off: %+v removed %d", local, removed)
	}
	a.count(0, `SELECT COUNT(*) FROM message_tags mt JOIN messages m ON m.id=mt.message_id WHERE mt.tag_id=? AND m.timeline_id<>?`, work.ID, alpha.ID)
	a.count(2, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, work.ID)
	a.count(1, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, d1.ID)
	a.count(1, `SELECT COUNT(*) FROM tags WHERE id=? AND timeline_id=?`, work.ID, alpha.ID)
	if a.catalog().Revision == revision {
		t.Fatal("turning sharing off kept the revision")
	}
	page := a.tagStream(scopeBase(beta.ID), betaCursor, 100)
	if len(page.Changes) != 1 || page.Changes[0].ID != b1.ID || len(page.Changes[0].Tags) != 0 || page.Revision != a.catalog().Revision {
		t.Fatalf("beta stream after sharing off: %+v", page)
	}
	page = a.tagStream(scopeBase(defaultTimelineID), defaultCursor, 100)
	if len(page.Changes) != 1 || page.Changes[0].ID != d1.ID || !slices.Equal(page.Changes[0].Tags, []string{other.ID}) {
		t.Fatalf("default stream after sharing off: %+v", page)
	}
	if page := a.tagStream(scopeBase(alpha.ID), alphaCursor, 100); len(page.Changes) != 0 {
		t.Fatalf("alpha assignments changed: %+v", page)
	}
	if u := a.usage(work.ID); u.Total != 2 || len(u.Timelines) != 1 || u.Timelines[alpha.ID] != 2 {
		t.Fatalf("usage after sharing off = %+v", u)
	}
	// A local tag is assignable only in its own timeline and cannot move.
	revision = a.catalog().Revision
	a.callCode("POST", scopeBase(beta.ID)+"/messages/tags", tagBody([]string{b1.ID}, []string{work.ID}, nil), 409, "tag_not_allowed")
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q,"timeline_id":%q}`, revision, beta.ID), 400, "invalid_request")
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q,"scope":"timeline","timeline_id":%q}`, revision, beta.ID), 400, "invalid_request")
	if tag, removed := a.patchTag(work.ID, revision, fmt.Sprintf(`,"scope":"timeline","timeline_id":%q`, alpha.ID), 200); removed != 0 || tag.TimelineID != alpha.ID || a.catalog().Revision != revision {
		t.Fatalf("same-timeline no-op: %+v %d", tag, removed)
	}
	// Local renames clash only with what is available in alpha.
	a.createTag(localTagBody("Beta only", "green", beta.ID))
	if tag, _ := a.patchTag(work.ID, a.catalog().Revision, `,"name":"Beta only"`, 200); tag.Name != "Beta only" || tag.TimelineID != alpha.ID {
		t.Fatalf("local rename: %+v", tag)
	}
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q,"name":"OTHER"}`, a.catalog().Revision), 409, "tag_name_taken")
	// Sharing back on is blocked while another timeline has the name.
	revision = a.catalog().Revision
	a.callCode("PATCH", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q,"scope":"all"}`, revision), 409, "tag_name_taken")
	shared, removed := a.patchTag(work.ID, revision, `,"scope":"all","name":"Work","color":"purple"`, 200)
	if removed != 0 || shared.Scope != "all" || shared.TimelineID != "" || shared.Color != "purple" || shared.Count != 2 {
		t.Fatalf("sharing on: %+v", shared)
	}
	a.count(1, `SELECT COUNT(*) FROM tags WHERE id=? AND timeline_id IS NULL`, work.ID)
	a.tag(scopeBase(beta.ID), []string{b1.ID}, []string{work.ID}, nil)

	// Delete removes every assignment and reports each message once.
	cursor := a.tagStream(scopeBase(alpha.ID), 0, 100).Next
	for _, body := range []string{`{}`, `{"expected_revision":"x"}`, `{"expected_revision":"` + strings.Repeat("0", 32) + `","x":1}`} {
		a.callCode("DELETE", tagsPath+"/"+work.ID, body, 400, "invalid_request")
	}
	revision = a.catalog().Revision
	a.callCode("DELETE", tagsPath+"/"+strings.Repeat("b", 32), fmt.Sprintf(`{"expected_revision":%q}`, revision), 404, "not_found")
	var deleted map[string]int64
	w := a.call("DELETE", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q}`, revision), 200)
	assertJSONKeys(t, w.Body.Bytes(), "delete", []string{"removed"})
	decodeResponse(t, w, &deleted)
	if deleted["removed"] != 3 {
		t.Fatalf("deleted = %v", deleted)
	}
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, work.ID)
	a.count(0, `SELECT COUNT(*) FROM tags WHERE id=?`, work.ID)
	a.count(1, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, other.ID)
	page = a.tagStream(scopeBase(alpha.ID), cursor, 100)
	if len(page.Changes) != 2 || page.Changes[0].ID != a1.ID || page.Changes[1].ID != a2.ID || len(page.Changes[0].Tags) != 0 {
		t.Fatalf("alpha stream after delete: %+v", page)
	}
	a.callCode("GET", tagsPath+"/"+work.ID+"/usage", "", 404, "not_found")
	a.callCode("GET", tagsPath+"/not-a-tag/usage", "", 404, "not_found")
	if a.catalog().Revision == revision {
		t.Fatal("delete kept the revision")
	}
}

func copyBody(revision, from, to string, ids ...string) string {
	if ids == nil {
		ids = []string{}
	}
	raw, _ := json.Marshal(map[string]any{"expected_revision": revision, "from_timeline": from, "to_timeline": to, "tag_ids": ids})
	return string(raw)
}

type copyReply struct {
	Created []tagEntry `json:"created"`
	Skipped []tagSkip  `json:"skipped"`
}

func (a *lifecycleApp) copyTags(body string) copyReply {
	a.t.Helper()
	w := a.call("POST", tagsPath+"/copy", body, 200)
	assertJSONKeys(a.t, w.Body.Bytes(), "copy", []string{"created", "skipped"})
	var reply copyReply
	decodeResponse(a.t, w, &reply)
	if reply.Created == nil || reply.Skipped == nil {
		a.t.Fatalf("copy reply %s", w.Body.String())
	}
	return reply
}

func TestTagCopy(t *testing.T) {
	a := newLifecycleApp(t)
	from, to, third := catalogCreate(t, a.h, a.dev.Token, "From"), catalogCreate(t, a.h, a.dev.Token, "To"), catalogCreate(t, a.h, a.dev.Token, "Third")
	global := a.createTag(`{"name":"Global","color":"blue","scope":"all"}`)
	red := a.createTag(localTagBody("Red", "red", from.ID))
	green := a.createTag(localTagBody("Green", "green", from.ID))
	dup := a.createTag(localTagBody("Dup", "pink", from.ID))
	a.createTag(localTagBody("DUP", "gray", to.ID))
	foreign := a.createTag(localTagBody("Foreign", "teal", third.ID))
	m := a.send(scopeBase(from.ID), `{"text":"tagged"}`)
	a.tag(scopeBase(from.ID), []string{m.ID}, []string{red.ID, green.ID}, nil)
	revision := a.catalog().Revision

	// Rejected copies change nothing.
	zero := strings.Repeat("0", 32)
	for _, body := range []string{`{}`, copyBody("x", from.ID, to.ID, red.ID), copyBody(revision, from.ID, from.ID, red.ID),
		copyBody(revision, from.ID, to.ID), copyBody(revision, from.ID, to.ID, red.ID, red.ID), copyBody(revision, from.ID, to.ID, "Red"),
		copyBody(revision, "From", to.ID, red.ID), copyBody(revision, from.ID, "", red.ID),
		fmt.Sprintf(`{"expected_revision":%q,"from_timeline":%q,"to_timeline":%q,"tag_ids":%q}`, revision, from.ID, to.ID, red.ID),
		fmt.Sprintf(`{"expected_revision":%q,"from_timeline":%q,"to_timeline":%q}`, revision, from.ID, to.ID),
		fmt.Sprintf(`{"expected_revision":%q,"from_timeline":%q,"to_timeline":%q,"tag_ids":[%q],"x":1}`, revision, from.ID, to.ID, red.ID)} {
		a.callCode("POST", tagsPath+"/copy", body, 400, "invalid_request")
	}
	many := make([]string, maxTags+1)
	for i := range many {
		many[i] = fmt.Sprintf("%032x", i)
	}
	a.callCode("POST", tagsPath+"/copy", copyBody(revision, from.ID, to.ID, many...), 400, "invalid_request")
	a.callCode("POST", tagsPath+"/copy", copyBody(zero, from.ID, to.ID, red.ID), 409, "tags_changed")
	a.callCode("POST", tagsPath+"/copy", copyBody(revision, strings.Repeat("f", 32), to.ID, red.ID), 404, "timeline_not_found")
	a.callCode("POST", tagsPath+"/copy", copyBody(revision, from.ID, strings.Repeat("f", 32), red.ID), 404, "timeline_not_found")
	for _, id := range []string{global.ID, foreign.ID, strings.Repeat("e", 32)} {
		a.callCode("POST", tagsPath+"/copy", copyBody(revision, from.ID, to.ID, red.ID, id), 409, "tag_not_allowed")
	}
	if c := a.catalog(); c.Revision != revision || len(c.Tags) != 6 {
		t.Fatalf("a rejected copy changed the catalog: %+v", c)
	}

	reply := a.copyTags(copyBody(revision, from.ID, to.ID, green.ID, dup.ID, red.ID))
	if len(reply.Created) != 2 || len(reply.Skipped) != 1 || reply.Skipped[0] != (tagSkip{ID: dup.ID, Name: "Dup"}) {
		t.Fatalf("copy = %+v", reply)
	}
	for i, source := range []tagEntry{green, red} {
		got := reply.Created[i]
		if !validID(got.ID) || got.ID == source.ID || got.Name != source.Name || got.Color != source.Color || got.Scope != "timeline" || got.TimelineID != to.ID || got.Count != 0 {
			t.Fatalf("copied tag %d = %+v from %+v", i, got, source)
		}
		a.count(0, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, got.ID)
	}
	a.count(2, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, m.ID)
	a.count(3, `SELECT COUNT(*) FROM tags WHERE timeline_id=?`, from.ID)
	a.count(3, `SELECT COUNT(*) FROM tags WHERE timeline_id=?`, to.ID)
	after := a.catalog()
	if after.Revision == revision || len(after.Tags) != 8 {
		t.Fatalf("copy catalog: %+v", after)
	}
	// Everything already there: nothing created, the revision stays.
	again := a.copyTags(copyBody(after.Revision, from.ID, to.ID, red.ID, green.ID))
	if len(again.Created) != 0 || len(again.Skipped) != 2 || again.Skipped[0].ID != red.ID || again.Skipped[1].ID != green.ID {
		t.Fatalf("repeat copy = %+v", again)
	}
	if a.catalog().Revision != after.Revision {
		t.Fatal("a copy that created nothing changed the revision")
	}
	// The copies are independent local tags of the target.
	copied := reply.Created[1]
	n := a.send(scopeBase(to.ID), `{"text":"in target"}`)
	a.tag(scopeBase(to.ID), []string{n.ID}, []string{copied.ID}, nil)
	a.callCode("POST", scopeBase(to.ID)+"/messages/tags", tagBody([]string{n.ID}, []string{red.ID}, nil), 409, "tag_not_allowed")
	a.callCode("POST", tagsPath+"/copy", copyBody(after.Revision, to.ID, from.ID, global.ID), 409, "tag_not_allowed")
	// The limit is atomic: no partial copy.
	for i := len(a.catalog().Tags); i < maxTags-1; i++ {
		a.createTag(localTagBody(fmt.Sprintf("Fill %02d", i), "yellow", third.ID))
	}
	full := a.catalog().Revision
	a.callCode("POST", tagsPath+"/copy", copyBody(full, from.ID, third.ID, red.ID, green.ID), 409, "tag_limit")
	a.count(maxTags-1, `SELECT COUNT(*) FROM tags`)
	a.count(0, `SELECT COUNT(*) FROM tags WHERE timeline_id=? AND name IN ('Red','Green')`, third.ID)
	if a.catalog().Revision != full {
		t.Fatal("a copy over the limit changed the revision")
	}
}

func TestTagAssignmentIsAtomicAndIdempotent(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Named")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	y := a.createTag(`{"name":"Y","color":"green","scope":"all"}`)
	listed := a.createTag(localTagBody("Named only", "red", named.ID))
	own := a.createTag(localTagBody("Default only", "gray", defaultTimelineID))
	m1, m2 := a.send("/api/v1", `{"text":"one"}`), a.send("/api/v1", `{"text":"two"}`)
	n1 := a.send(scopeBase(named.ID), `{"text":"named"}`)
	gone := a.send("/api/v1", `{"text":"gone"}`)
	a.call("DELETE", "/api/v1/messages/"+gone.ID, "", 200)
	base := scopeBase(defaultTimelineID)

	first := a.tag("/api/v1", []string{m1.ID}, []string{x.ID}, nil)
	if !slices.Equal(first[0].Tags, []string{x.ID}) || first[0].Sequence <= 0 {
		t.Fatalf("first assignment %+v", first)
	}
	var cursor int64
	readCursor := func() int64 {
		var c int64
		if err := a.store.db.QueryRow(`SELECT tag_cursor FROM timelines WHERE id='default'`).Scan(&c); err != nil {
			t.Fatal(err)
		}
		return c
	}
	cursor = readCursor()
	// Repeats and removals of absent tags allocate nothing.
	for _, op := range []struct{ add, remove []string }{{[]string{x.ID}, nil}, {nil, []string{y.ID}}, {nil, []string{strings.Repeat("c", 32)}}} {
		again := a.tag(base, []string{m1.ID}, op.add, op.remove)
		if again[0].Sequence != first[0].Sequence || !slices.Equal(again[0].Tags, []string{x.ID}) {
			t.Fatalf("no-op allocated or changed state: %+v", again)
		}
	}
	if readCursor() != cursor {
		t.Fatal("a no-op advanced the tag cursor")
	}
	untouched := a.tag(base, []string{m2.ID}, nil, []string{x.ID})
	if untouched[0].Sequence != 0 || len(untouched[0].Tags) != 0 {
		t.Fatalf("never-tagged no-op = %+v", untouched)
	}
	both := a.tag(base, []string{m1.ID, m2.ID}, []string{y.ID}, []string{x.ID})
	if !slices.Equal(both[0].Tags, []string{y.ID}) || !slices.Equal(both[1].Tags, []string{y.ID}) || both[0].Sequence <= first[0].Sequence || both[1].Sequence <= both[0].Sequence {
		t.Fatalf("add and remove: %+v", both)
	}
	sorted := a.tag(base, []string{m1.ID}, []string{x.ID}, nil)
	if want := []string{x.ID, y.ID}; !slices.Equal(sorted[0].Tags, slices.Sorted(slices.Values(want))) {
		t.Fatalf("tags not sorted: %+v", sorted)
	}
	snapshot := func() string {
		var s string
		if err := a.store.db.QueryRow(`SELECT COALESCE(group_concat(message_id||tag_id),'')||(SELECT COALESCE(max(sequence),0) FROM message_tag_states) FROM (SELECT * FROM message_tags ORDER BY 1,2)`).Scan(&s); err != nil {
			t.Fatal(err)
		}
		return s
	}
	before := snapshot()
	for _, c := range []struct {
		ids, add []string
		status   int
		code     string
	}{
		{[]string{m1.ID, strings.Repeat("d", 32)}, []string{y.ID}, 404, "not_found"},
		{[]string{m2.ID, gone.ID}, []string{x.ID}, 404, "not_found"},
		{[]string{m2.ID, n1.ID}, []string{x.ID}, 404, "not_found"},
		{[]string{m2.ID}, []string{x.ID, listed.ID}, 409, "tag_not_allowed"},
		{[]string{m2.ID}, []string{y.ID, own.ID, listed.ID}, 409, "tag_not_allowed"},
		{[]string{m2.ID}, []string{strings.Repeat("e", 32)}, 409, "tag_not_allowed"},
	} {
		a.callCode("POST", base+"/messages/tags", tagBody(c.ids, c.add, nil), c.status, c.code)
	}
	many := make([]string, maxTaggedMessages+1)
	for i := range many {
		many[i] = fmt.Sprintf("%032x", i)
	}
	for _, body := range []string{
		`{}`, `{"message_ids":[]}`, tagBody(nil, []string{x.ID}, nil), tagBody([]string{}, []string{x.ID}, nil),
		tagBody([]string{m1.ID}, nil, nil), tagBody([]string{m1.ID}, []string{}, []string{}), tagBody([]string{m1.ID, m1.ID}, []string{x.ID}, nil),
		tagBody([]string{m1.ID}, []string{x.ID, x.ID}, nil), tagBody([]string{m1.ID}, []string{x.ID}, []string{x.ID}),
		tagBody([]string{"M1"}, []string{x.ID}, nil), tagBody([]string{m1.ID}, []string{"x"}, nil), tagBody(many, []string{x.ID}, nil),
		`{"message_ids":["` + m1.ID + `"],"add":null}`, `{"message_ids":["` + m1.ID + `"],"add":["` + x.ID + `"],"extra":1}`,
	} {
		a.callCode("POST", base+"/messages/tags", body, 400, "invalid_request")
	}
	if snapshot() != before {
		t.Fatal("a rejected assignment changed tags or states")
	}
	inNamed := a.tag(scopeBase(named.ID), []string{n1.ID}, []string{listed.ID, x.ID}, nil)
	if len(inNamed[0].Tags) != 2 {
		t.Fatalf("named assignment %+v", inNamed)
	}
	a.callCode("POST", scopeBase(strings.Repeat("f", 32))+"/messages/tags", tagBody([]string{n1.ID}, []string{x.ID}, nil), 404, "timeline_not_found")

	// Message rows carry tags only when non-empty.
	a.tag(base, []string{m2.ID}, nil, []string{y.ID})
	var raw struct{ Messages []map[string]any }
	decodeResponse(t, a.call("GET", base+"/messages", "", 200), &raw)
	for _, m := range raw.Messages {
		tags, has := m["tags"]
		switch m["id"] {
		case m1.ID:
			if !has || len(tags.([]any)) != 2 {
				t.Fatalf("m1 row tags = %v", m)
			}
		case m2.ID:
			if has {
				t.Fatalf("an untagged row has tags: %v", m)
			}
		}
	}

	reader, writer := a.issue("read"), a.issue("read_write")
	a.callAs(reader, "POST", base+"/messages/tags", tagBody([]string{m2.ID}, []string{x.ID}, nil), 403)
	a.callAs(reader, "POST", "/api/v1/messages/tags", tagBody([]string{m2.ID}, []string{x.ID}, nil), 403)
	a.callAs(writer, "POST", "/api/v1/messages/tags", tagBody([]string{m2.ID}, []string{x.ID}, nil), 200)

	// A local tag is assignable only in its own timeline.
	if got := a.tag(base, []string{m2.ID}, []string{own.ID}, nil); !slices.Contains(got[0].Tags, own.ID) {
		t.Fatalf("own local tag: %+v", got)
	}
	a.callCode("POST", scopeBase(named.ID)+"/messages/tags", tagBody([]string{n1.ID}, []string{own.ID}, nil), 409, "tag_not_allowed")
	if tag := a.catalogTag(own.ID); tag.Scope != "timeline" || tag.TimelineID != defaultTimelineID || tag.Count != 1 {
		t.Fatalf("own tag entry %+v", tag)
	}
}

func TestTagStreamHistoryMarksAndRecallWins(t *testing.T) {
	a := newLifecycleApp(t)
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	base := scopeBase(defaultTimelineID)
	m1, m2, m3 := a.send(base, `{"text":"one"}`), a.send(base, `{"text":"two"}`), a.send(base, `{"text":"three"}`)
	for _, m := range []Message{m1, m2, m3} {
		a.tag(base, []string{m.ID}, []string{x.ID}, nil)
	}
	last := a.tag(base, []string{m1.ID}, nil, []string{x.ID})[0]
	page := a.tagStream(base, 0, 2)
	if len(page.Changes) != 2 || page.Changes[0].ID != m2.ID || page.Changes[1].ID != m3.ID || page.Next != page.Changes[1].Sequence ||
		page.Changes[0].Sequence >= page.Changes[1].Sequence || !slices.Equal(page.Changes[0].Tags, []string{x.ID}) {
		t.Fatalf("first tag page: %+v", page)
	}
	page = a.tagStream(base, page.Next, 2)
	if len(page.Changes) != 1 || page.Changes[0].ID != m1.ID || page.Changes[0].Tags == nil || len(page.Changes[0].Tags) != 0 || page.Changes[0].Sequence != last.Sequence || page.Next != last.Sequence {
		t.Fatalf("second tag page: %+v", page)
	}
	if empty := a.tagStream(base, page.Next, 2); len(empty.Changes) != 0 || empty.Next != page.Next {
		t.Fatalf("caught-up page: %+v", empty)
	}
	if page.Revision != a.catalog().Revision {
		t.Fatal("tags_revision differs from the catalog")
	}
	// Opting in leaves the legacy projection, like after_favorite.
	w := a.call("GET", "/api/v1/messages?after_tag=0", "", 200)
	assertJSONKeys(t, w.Body.Bytes(), "unscoped tag page", []string{"messages", "next_cursor", "retracted_ids", "next_retraction_cursor", "tag_changes", "next_tag_cursor", "tags_revision"})
	var unscoped tagPage
	decodeResponse(t, w, &unscoped)
	if len(unscoped.Messages) != 3 || !slices.Equal(unscoped.Messages[1].Tags, []string{x.ID}) {
		t.Fatalf("unscoped opt-in rows: %+v", unscoped.Messages)
	}
	assertJSONKeys(t, a.call("GET", base+"/messages", "", 200).Body.Bytes(), "no opt-in", []string{"messages", "next_cursor", "retracted_ids", "next_retraction_cursor"})
	for _, q := range []string{"after_tag=-1", "after_tag=x", "after_tag=", "after_tag=1&after_tag=2"} {
		a.callCode("GET", base+"/messages?"+q, "", 400, "invalid_request")
	}

	marks := func() historyPage {
		t.Helper()
		var h historyPage
		decodeResponse(t, a.call("GET", base+"/messages?history=timeline", "", 200), &h)
		return h
	}
	h := marks()
	if h.NextTagCursor != last.Sequence || h.TagsRevision != page.Revision {
		t.Fatalf("history marks %d %q, want %d %q", h.NextTagCursor, h.TagsRevision, last.Sequence, page.Revision)
	}
	if fav := a.call("GET", base+"/messages?history=favorites", "", 200); !strings.Contains(fav.Body.String(), `"next_tag_cursor":`+fmt.Sprint(last.Sequence)) {
		t.Fatalf("favorites history marks: %s", fav.Body.String())
	}
	// A recall wins at intent time, before cleanup runs.
	if _, err := a.store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,?)`, m3.ID, defaultTimelineID); err != nil {
		t.Fatal(err)
	}
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, m3.ID)
	a.count(0, `SELECT COUNT(*) FROM message_tag_states WHERE message_id=?`, m3.ID)
	if page := a.tagStream(base, 0, 100); len(page.Changes) != 2 || slices.ContainsFunc(page.Changes, func(c tagChange) bool { return c.ID == m3.ID }) {
		t.Fatalf("recalled message in tag stream: %+v", page)
	}
	if got := a.catalogTag(x.ID); got.Count != 1 {
		t.Fatalf("count after recall intent = %d", got.Count)
	}
	if err := a.store.cleanupRetractions(t.Context()); err != nil {
		t.Fatal(err)
	}
	if h := marks(); h.NextTagCursor != last.Sequence {
		t.Fatal("history tag cursor moved backwards")
	}
}

func TestTagRowsLeaveWithRecallClearAndTimelineRemoval(t *testing.T) {
	a := newLifecycleApp(t)
	named, kept := catalogCreate(t, a.h, a.dev.Token, "Removed"), catalogCreate(t, a.h, a.dev.Token, "Kept")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	only := a.createTag(localTagBody("Only removed", "red", named.ID))
	keptLocal := a.createTag(localTagBody("Kept local", "teal", kept.ID))
	rows := func(id string) {
		t.Helper()
		a.count(0, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, id)
		a.count(0, `SELECT COUNT(*) FROM message_tag_states WHERE message_id=?`, id)
	}
	// Manual recall.
	recalled := a.send("/api/v1", `{"text":"recall me"}`)
	a.tag("/api/v1", []string{recalled.ID}, []string{x.ID}, nil)
	a.call("DELETE", "/api/v1/messages/"+recalled.ID, "", 200)
	rows(recalled.ID)
	// Clear keeps other timelines' tags and the cleared timeline's local tags.
	cleared := a.send(scopeBase(kept.ID), `{"text":"cleared"}`)
	survivor := a.send("/api/v1", `{"text":"survivor"}`)
	a.tag(scopeBase(kept.ID), []string{cleared.ID}, []string{x.ID, keptLocal.ID}, nil)
	a.tag("/api/v1", []string{survivor.ID}, []string{x.ID}, nil)
	info := catalogGet(t, a.h, a.dev.Token, kept.ID)
	a.call("POST", catalogPath+"/"+kept.ID+"/clear", catalogPhrase("Delete all", info.Revision), 200)
	rows(cleared.ID)
	a.count(1, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, survivor.ID)
	if tag := a.catalogTag(keptLocal.ID); tag.Count != 0 || tag.TimelineID != kept.ID {
		t.Fatalf("local tag after clear: %+v", tag)
	}
	// Expiry.
	expiring := a.send("/api/v1", `{"text":"expiring","expires_in":60}`)
	a.tag("/api/v1", []string{expiring.ID}, []string{x.ID}, nil)
	a.sweep(assertExpiry(t, expiring, 60), 1)
	rows(expiring.ID)
	// Timeline removal deletes its local tags; global tags lose only its rows.
	inRemoved := a.send(scopeBase(named.ID), `{"text":"in removed"}`)
	a.tag(scopeBase(named.ID), []string{inRemoved.ID}, []string{x.ID, only.ID}, nil)
	revision := a.catalog().Revision
	info = catalogGet(t, a.h, a.dev.Token, named.ID)
	a.call("DELETE", catalogPath+"/"+named.ID, catalogPhrase("Delete timeline", info.Revision), 200)
	rows(inRemoved.ID)
	a.count(0, `SELECT COUNT(*) FROM tags WHERE id=? OR timeline_id=?`, only.ID, named.ID)
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, only.ID)
	c := a.catalog()
	if c.Revision == revision || len(c.Tags) != 2 {
		t.Fatalf("catalog after removing a timeline with local tags: %+v (was %s)", c, revision)
	}
	if tag := a.catalogTag(x.ID); tag.Count != 1 || tag.Scope != "all" {
		t.Fatalf("x after removal = %+v", tag)
	}
	a.callCode("GET", tagsPath+"/"+only.ID+"/usage", "", 404, "not_found")
	a.count(1, `SELECT COUNT(*) FROM message_tags`)
	a.count(1, `SELECT COUNT(*) FROM message_tag_states`)
	// Removing a timeline without local tags keeps the revision.
	plain := catalogCreate(t, a.h, a.dev.Token, "Plain")
	plainMessage := a.send(scopeBase(plain.ID), `{"text":"plain"}`)
	a.tag(scopeBase(plain.ID), []string{plainMessage.ID}, []string{x.ID}, nil)
	revision = a.catalog().Revision
	info = catalogGet(t, a.h, a.dev.Token, plain.ID)
	a.call("DELETE", catalogPath+"/"+plain.ID, catalogPhrase("Delete timeline", info.Revision), 200)
	rows(plainMessage.ID)
	if a.catalog().Revision != revision {
		t.Fatal("removing a timeline without local tags changed tags_revision")
	}
}

// Repeated kind and tag: OR within each, AND between them. One value reads as before.
func TestSearchSeveralKindsAndTags(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Elsewhere")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	y := a.createTag(`{"name":"Y","color":"green","scope":"all"}`)
	away := a.createTag(localTagBody("Away", "red", named.ID))
	upload := func(name string) (m Message) {
		decodeResponse(t, a.upload(a.dev.Token, "/api/v1", name, "png bytes"), &m)
		return m
	}
	t1 := a.send("/api/v1", `{"text":"plain tagged"}`)
	l1 := a.send("/api/v1", `{"text":"see https://example.com/one"}`)
	img := upload("photo.png")
	l2 := a.send("/api/v1", `{"text":"see https://example.com/two"}`)
	img2 := upload("other.png")
	a.tag("/api/v1", []string{t1.ID, img.ID}, []string{x.ID}, nil)
	a.tag("/api/v1", []string{l1.ID}, []string{y.ID}, nil)
	search := func(path string, want ...Message) messagePage {
		t.Helper()
		var page messagePage
		decodeResponse(t, a.call("GET", path, "", 200), &page)
		var got, expected []string
		for _, m := range page.Messages {
			got = append(got, m.ID)
		}
		for _, m := range want {
			expected = append(expected, m.ID)
		}
		if !slices.Equal(got, expected) {
			t.Fatalf("%s = %v, want %v", path, got, expected)
		}
		return page
	}
	const base = "/api/v1/search?"
	// A single value is unchanged.
	search(base+"kind=media", img2, img)
	search(base+"tag="+x.ID, img, t1)
	search(base+"kind=all&tag="+y.ID, l1)
	// OR within kinds, OR within tags, AND across.
	search(base+"kind=media&kind=link", img2, l2, img, l1)
	search(base+"tag="+x.ID+"&tag="+y.ID, img, l1, t1)
	search(base+"kind=media&kind=link&tag="+x.ID+"&tag="+y.ID, img, l1)
	search(base+"kind=link&tag="+x.ID)
	search(base+"q=one&kind=media&kind=link&tag="+x.ID+"&tag="+y.ID, l1)
	// Paging keeps the whole query.
	first := search(base+"kind=media&kind=link&tag="+x.ID+"&tag="+y.ID+"&limit=1", img)
	if first.NextBefore != img.Sequence {
		t.Fatalf("next_before = %d, want %d", first.NextBefore, img.Sequence)
	}
	search(base+"kind=media&kind=link&tag="+x.ID+"&tag="+y.ID+"&limit=1&before="+fmt.Sprint(first.NextBefore), l1)
	// A tag that exists but is not available here matches nothing; an unknown one is 404.
	search(base+"tag="+away.ID)
	search(base+"tag="+x.ID+"&tag="+away.ID, img, t1)
	a.callCode("GET", base+"tag="+x.ID+"&tag="+strings.Repeat("a", 32), "", 404, "not_found")
	// Limits and malformed repeats.
	many := make([]string, maxTags+1)
	for i := range many {
		many[i] = "tag=" + fmt.Sprintf("%032x", i+1)
	}
	for _, q := range []string{"kind=media&kind=media", "kind=all&kind=media", "kind=media&kind=", "kind=media&kind=any",
		"tag=" + x.ID + "&tag=", "tag=" + x.ID + "&tag=abc", strings.Join(many, "&"), "q=a&q=b", "limit=1&limit=2&kind=media"} {
		a.callCode("GET", base+q, "", 400, "invalid_request")
	}
	a.callCode("GET", base+strings.Join(many[:maxTags], "&"), "", 404, "not_found")
}

func TestSearchTagFilter(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Elsewhere")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	listed := a.createTag(localTagBody("Listed", "red", named.ID))
	t1 := a.send("/api/v1", `{"text":"alpha tagged"}`)
	t2 := a.send("/api/v1", `{"text":"beta tagged"}`)
	t3 := a.send("/api/v1", `{"text":"alpha untagged"}`)
	w := a.upload(a.dev.Token, "/api/v1", "photo.png", "png bytes")
	var image Message
	decodeResponse(t, w, &image)
	n1 := a.send(scopeBase(named.ID), `{"text":"alpha listed"}`)
	a.tag("/api/v1", []string{t1.ID, t2.ID, image.ID}, []string{x.ID}, nil)
	a.tag(scopeBase(named.ID), []string{n1.ID}, []string{x.ID, listed.ID}, nil)
	search := func(path string, want ...Message) {
		t.Helper()
		var page messagePage
		decodeResponse(t, a.call("GET", path, "", 200), &page)
		var got, expected []string
		for _, m := range page.Messages {
			got = append(got, m.ID)
		}
		for _, m := range want {
			expected = append(expected, m.ID)
		}
		if !slices.Equal(got, expected) {
			t.Fatalf("%s = %v, want %v", path, got, expected)
		}
	}
	search("/api/v1/search?tag="+x.ID, image, t2, t1)
	search("/api/v1/search?q=alpha&tag="+x.ID, t1)
	search("/api/v1/search?q=alpha", t3, t1)
	search("/api/v1/search?kind=text&tag="+x.ID, t2, t1)
	search("/api/v1/search?kind=media&tag="+x.ID, image)
	search("/api/v1/search?kind=media&q=photo", image)
	search("/api/v1/search?kind=all&tag="+x.ID+"&limit=1&before="+fmt.Sprint(image.Sequence), t2)
	search("/api/v1/search?tag=" + listed.ID)
	search(scopeBase(named.ID)+"/search?tag="+listed.ID, n1)
	search(scopeBase(named.ID)+"/search?q=alpha&tag="+x.ID, n1)
	a.callCode("GET", "/api/v1/search?tag="+strings.Repeat("a", 32), "", 404, "not_found")
	for _, q := range []string{"tag=abc", "tag=", "tag=" + x.ID + "&tag=" + x.ID, "kind=all", "", "tag=" + strings.ToUpper(x.ID), "tags=" + x.ID} {
		a.callCode("GET", "/api/v1/search?"+q, "", 400, "invalid_request")
	}
	reader := a.issue("read")
	assertBodyContains(t, a.callAs(reader, "GET", "/api/v1/search?tag="+x.ID, "", 200), t1.ID)
}

func TestTagIntegrationPermissions(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Named")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	local := a.createTag(localTagBody("Local", "red", defaultTimelineID))
	m := a.send("/api/v1", `{"text":"tagged"}`)
	revision := a.catalog().Revision
	for _, scope := range []string{"read", "read_write"} {
		token := a.issue(scope)
		a.callAs(token, "GET", tagsPath, "", 200)
		a.callAs(token, "GET", tagsPath+"/"+x.ID+"/usage", "", 200)
		a.callAs(token, "POST", tagsPath, `{"name":"Token tag","color":"red","scope":"all"}`, 403)
		a.callAs(token, "PATCH", tagsPath+"/"+x.ID, fmt.Sprintf(`{"expected_revision":%q,"name":"Renamed"}`, revision), 403)
		a.callAs(token, "DELETE", tagsPath+"/"+x.ID, fmt.Sprintf(`{"expected_revision":%q}`, revision), 403)
		a.callAs(token, "POST", tagsPath+"/copy", copyBody(revision, defaultTimelineID, named.ID, local.ID), 403)
		want := 403
		if scope == "read_write" {
			want = 200
		}
		a.callAs(token, "POST", scopeBase(defaultTimelineID)+"/messages/tags", tagBody([]string{m.ID}, []string{x.ID}, nil), want)
	}
	if c := a.catalog(); c.Revision != revision || len(c.Tags) != 2 || c.Tags[1].Name != "X" {
		t.Fatalf("a token changed the catalog: %+v", c)
	}
	for _, credential := range []string{"", "not-a-credential"} {
		a.callAs(credential, "GET", tagsPath, "", 401)
	}
}
