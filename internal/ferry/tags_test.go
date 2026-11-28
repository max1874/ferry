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

func TestTagCatalogRules(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Projects")
	empty := a.catalog()
	if len(empty.Tags) != 0 {
		t.Fatalf("new server has tags: %+v", empty)
	}
	w := a.call("POST", tagsPath, `{"name":"  Work  ","color":"blue","scope":"all"}`, 201)
	assertJSONKeys(t, w.Body.Bytes(), "created tag", []string{"id", "name", "color", "scope", "count"})
	var work tagEntry
	decodeResponse(t, w, &work)
	if work.Name != "Work" || work.Color != "blue" || work.Scope != "all" || work.Timelines != nil {
		t.Fatalf("created %+v", work)
	}
	w = a.call("POST", tagsPath, `{"name":"Nowhere","color":"gray","scope":"list","timelines":[]}`, 201)
	assertJSONKeys(t, w.Body.Bytes(), "list tag", []string{"id", "name", "color", "scope", "timelines", "count"})
	listed := a.createTag(fmt.Sprintf(`{"name":"Listed","color":"pink","scope":"list","timelines":[%q,"default"]}`, named.ID))
	if listed.Timelines == nil || !slices.Equal(*listed.Timelines, []string{named.ID, "default"}) && !slices.Equal(*listed.Timelines, []string{"default", named.ID}) {
		t.Fatalf("list scope = %+v", listed.Timelines)
	}
	a.createTag(`{"name":"` + strings.Repeat("é", 32) + `","color":"teal","scope":"all"}`)
	a.createTag(`{"name":"ΣΑΣ","color":"green","scope":"all"}`)
	for _, body := range []string{
		`{"color":"blue","scope":"all"}`, `{"name":"x","scope":"all"}`, `{"name":"x","color":"blue"}`,
		`{"name":"x","color":"black","scope":"all"}`, `{"name":"x","color":"Blue","scope":"all"}`, `{"name":"x","color":"blue","scope":"some"}`,
		`{"name":"x","color":"blue","scope":"list"}`, `{"name":"x","color":"blue","scope":"all","timelines":[]}`,
		`{"name":"x","color":"blue","scope":"list","timelines":null}`, `{"name":"x","color":"blue","scope":"list","timelines":["default","default"]}`,
		`{"name":"x","color":"blue","scope":"list","timelines":["Default"]}`, `{"name":"x","color":"blue","scope":"list","timelines":"default"}`,
		`{"name":"","color":"blue","scope":"all"}`, `{"name":"   ","color":"blue","scope":"all"}`,
		`{"name":"` + strings.Repeat("é", 33) + `","color":"blue","scope":"all"}`, `{"name":"a\u0007b","color":"blue","scope":"all"}`,
		`{"name":"\nwork","color":"blue","scope":"all"}`, `{"name":null,"color":"blue","scope":"all"}`, `{"name":7,"color":"blue","scope":"all"}`,
		`{"name":"\ud800","color":"blue","scope":"all"}`, `{"name":"x","color":"blue","scope":"all","id":"x"}`,
		`{"name":"x","name":"y","color":"blue","scope":"all"}`, `[]`, `{"name":"x","color":"blue","scope":"all"}{}`,
	} {
		a.callCode("POST", tagsPath, body, 400, "invalid_request")
	}
	for _, name := range []string{"WORK", " work", "wOrK", "σας", "ΣΑς"} {
		a.callCode("POST", tagsPath, fmt.Sprintf(`{"name":%q,"color":"red","scope":"all"}`, name), 409, "tag_name_taken")
	}
	a.callCode("POST", tagsPath, `{"name":"Lost","color":"red","scope":"list","timelines":["`+strings.Repeat("f", 32)+`"]}`, 404, "timeline_not_found")
	if r := authenticatedRequest(t, a.h, "POST", tagsPath, "", a.dev.Token); r.Code != 415 {
		t.Fatalf("missing JSON content type = %d", r.Code)
	}
	a.call("POST", tagsPath, `{"name":"`+strings.Repeat("a", 5000)+`","color":"red","scope":"all"}`, 413)
	if got := a.catalog(); len(got.Tags) != 5 {
		t.Fatalf("a rejected request changed the catalog: %+v", got)
	}
	revision := a.catalog().Revision
	if revision == empty.Revision {
		t.Fatal("catalog writes kept the revision")
	}
	for i := len(a.catalog().Tags); i < maxTags; i++ {
		a.createTag(fmt.Sprintf(`{"name":"Tag %02d","color":"yellow","scope":"all"}`, i))
	}
	a.callCode("POST", tagsPath, `{"name":"One too many","color":"red","scope":"all"}`, 409, "tag_limit")
	tags := a.catalog().Tags
	if len(tags) != maxTags || !slices.IsSortedFunc(tags, func(x, y tagEntry) int { return strings.Compare(searchFold(x.Name), searchFold(y.Name)) }) {
		t.Fatalf("catalog is not the %d tags sorted by name", maxTags)
	}
}

func TestTagPatchDeleteAndNarrowing(t *testing.T) {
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

	// Stale or malformed revisions change nothing.
	a.callCode("PATCH", tagsPath+"/"+work.ID, `{"expected_revision":"`+strings.Repeat("0", 32)+`","scope":"list","timelines":[]}`, 409, "tags_changed")
	a.callCode("DELETE", tagsPath+"/"+work.ID, `{"expected_revision":"`+strings.Repeat("0", 32)+`"}`, 409, "tags_changed")
	for _, body := range []string{`{}`, `{"expected_revision":""}`, `{"expected_revision":"x","name":"y"}`, `{"expected_revision":null}`,
		fmt.Sprintf(`{"expected_revision":%q,"color":"black"}`, start), fmt.Sprintf(`{"expected_revision":%q,"scope":"all","timelines":[]}`, start),
		fmt.Sprintf(`{"expected_revision":%q,"scope":"list"}`, start), fmt.Sprintf(`{"expected_revision":%q,"timelines":["default"]}`, start),
		fmt.Sprintf(`{"expected_revision":%q,"name":"x","name":"y"}`, start), fmt.Sprintf(`{"expected_revision":%q,"count":1}`, start)} {
		a.callCode("PATCH", tagsPath+"/"+work.ID, body, 400, "invalid_request")
	}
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

	// Narrow all -> [default, alpha]: exactly beta's assignment goes.
	narrowed, removed := a.patchTag(work.ID, revision, fmt.Sprintf(`,"scope":"list","timelines":[%q,"default"]`, alpha.ID), 200)
	if removed != 1 || narrowed.Scope != "list" || narrowed.Count != 3 || len(*narrowed.Timelines) != 2 {
		t.Fatalf("narrowed: %+v removed %d", narrowed, removed)
	}
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, b1.ID)
	a.count(4, `SELECT COUNT(*) FROM message_tags`)
	page := a.tagStream(scopeBase(beta.ID), betaCursor, 100)
	if len(page.Changes) != 1 || page.Changes[0].ID != b1.ID || len(page.Changes[0].Tags) != 0 || page.Revision != a.catalog().Revision {
		t.Fatalf("beta stream after narrowing: %+v", page)
	}
	// Removing alpha from the list removes both alpha assignments.
	revision = a.catalog().Revision
	alphaCursor := a.tagStream(scopeBase(alpha.ID), 0, 100).Next
	narrowed, removed = a.patchTag(work.ID, revision, `,"timelines":["default"]`, 200)
	if removed != 2 || narrowed.Count != 1 || !slices.Equal(*narrowed.Timelines, []string{"default"}) {
		t.Fatalf("second narrowing: %+v removed %d", narrowed, removed)
	}
	if page := a.tagStream(scopeBase(alpha.ID), alphaCursor, 100); len(page.Changes) != 2 || page.Changes[0].ID != a1.ID || page.Changes[1].ID != a2.ID {
		t.Fatalf("alpha stream after narrowing: %+v", page)
	}
	if u := a.usage(work.ID); u.Total != 1 || len(u.Timelines) != 1 || u.Timelines["default"] != 1 {
		t.Fatalf("usage after narrowing = %+v", u)
	}
	// Widening restores nothing.
	widened, removed := a.patchTag(work.ID, a.catalog().Revision, `,"scope":"all","color":"purple"`, 200)
	if removed != 0 || widened.Scope != "all" || widened.Timelines != nil || widened.Color != "purple" || widened.Count != 1 {
		t.Fatalf("widened: %+v", widened)
	}

	// Delete removes every assignment and reports each message once.
	a.tag(scopeBase(alpha.ID), []string{a1.ID}, []string{work.ID}, nil)
	cursor := a.tagStream(scopeBase(defaultTimelineID), 0, 100).Next
	for _, body := range []string{`{}`, `{"expected_revision":"x"}`, `{"expected_revision":"` + strings.Repeat("0", 32) + `","x":1}`} {
		a.callCode("DELETE", tagsPath+"/"+work.ID, body, 400, "invalid_request")
	}
	revision = a.catalog().Revision
	a.callCode("DELETE", tagsPath+"/"+strings.Repeat("b", 32), fmt.Sprintf(`{"expected_revision":%q}`, revision), 404, "not_found")
	var deleted map[string]int64
	w := a.call("DELETE", tagsPath+"/"+work.ID, fmt.Sprintf(`{"expected_revision":%q}`, revision), 200)
	assertJSONKeys(t, w.Body.Bytes(), "delete", []string{"removed"})
	decodeResponse(t, w, &deleted)
	if deleted["removed"] != 2 {
		t.Fatalf("deleted = %v", deleted)
	}
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, work.ID)
	a.count(0, `SELECT COUNT(*) FROM tags WHERE id=?`, work.ID)
	a.count(1, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, other.ID)
	page = a.tagStream(scopeBase(defaultTimelineID), cursor, 100)
	if len(page.Changes) != 1 || page.Changes[0].ID != d1.ID || !slices.Equal(page.Changes[0].Tags, []string{other.ID}) {
		t.Fatalf("default stream after delete: %+v", page)
	}
	a.callCode("GET", tagsPath+"/"+work.ID+"/usage", "", 404, "not_found")
	a.callCode("GET", tagsPath+"/not-a-tag/usage", "", 404, "not_found")
	if a.catalog().Revision == revision {
		t.Fatal("delete kept the revision")
	}
}

func TestTagAssignmentIsAtomicAndIdempotent(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Named")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	y := a.createTag(`{"name":"Y","color":"green","scope":"all"}`)
	listed := a.createTag(fmt.Sprintf(`{"name":"Named only","color":"red","scope":"list","timelines":[%q]}`, named.ID))
	none := a.createTag(`{"name":"Nowhere","color":"gray","scope":"list","timelines":[]}`)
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
		{[]string{m2.ID}, []string{none.ID}, 409, "tag_not_allowed"},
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
	only := a.createTag(fmt.Sprintf(`{"name":"Only removed","color":"red","scope":"list","timelines":[%q]}`, named.ID))
	shared := a.createTag(fmt.Sprintf(`{"name":"Shared","color":"teal","scope":"list","timelines":[%q,%q]}`, named.ID, kept.ID))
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
	// Clear keeps other timelines' tags.
	cleared := a.send(scopeBase(kept.ID), `{"text":"cleared"}`)
	survivor := a.send("/api/v1", `{"text":"survivor"}`)
	a.tag(scopeBase(kept.ID), []string{cleared.ID}, []string{x.ID, shared.ID}, nil)
	a.tag("/api/v1", []string{survivor.ID}, []string{x.ID}, nil)
	info := catalogGet(t, a.h, a.dev.Token, kept.ID)
	a.call("POST", catalogPath+"/"+kept.ID+"/clear", catalogPhrase("Delete all", info.Revision), 200)
	rows(cleared.ID)
	a.count(1, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, survivor.ID)
	// Expiry.
	expiring := a.send("/api/v1", `{"text":"expiring","expires_in":60}`)
	a.tag("/api/v1", []string{expiring.ID}, []string{x.ID}, nil)
	a.sweep(assertExpiry(t, expiring, 60), 1)
	rows(expiring.ID)
	// Timeline removal.
	inRemoved := a.send(scopeBase(named.ID), `{"text":"in removed"}`)
	a.tag(scopeBase(named.ID), []string{inRemoved.ID}, []string{x.ID, only.ID, shared.ID}, nil)
	revision := a.catalog().Revision
	info = catalogGet(t, a.h, a.dev.Token, named.ID)
	a.call("DELETE", catalogPath+"/"+named.ID, catalogPhrase("Delete timeline", info.Revision), 200)
	rows(inRemoved.ID)
	a.count(0, `SELECT COUNT(*) FROM tag_timelines WHERE timeline_id=?`, named.ID)
	c := a.catalog()
	if c.Revision == revision {
		t.Fatal("removing a listed timeline kept tags_revision")
	}
	for _, tag := range c.Tags {
		switch tag.ID {
		case only.ID:
			if tag.Timelines == nil || len(*tag.Timelines) != 0 || tag.Count != 0 {
				t.Fatalf("tag that lost its last timeline: %+v", tag)
			}
		case shared.ID:
			if tag.Timelines == nil || !slices.Equal(*tag.Timelines, []string{kept.ID}) {
				t.Fatalf("shared tag: %+v", tag)
			}
		case x.ID:
			if tag.Count != 1 {
				t.Fatalf("x count = %d", tag.Count)
			}
		}
	}
	a.count(1, `SELECT COUNT(*) FROM message_tags`)
	a.count(1, `SELECT COUNT(*) FROM message_tag_states`)
	// Removing an unlisted timeline keeps the revision.
	plain := catalogCreate(t, a.h, a.dev.Token, "Plain")
	revision = a.catalog().Revision
	info = catalogGet(t, a.h, a.dev.Token, plain.ID)
	a.call("DELETE", catalogPath+"/"+plain.ID, catalogPhrase("Delete timeline", info.Revision), 200)
	if a.catalog().Revision != revision {
		t.Fatal("removing an unlisted timeline changed tags_revision")
	}
}

func TestSearchTagFilter(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Elsewhere")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	listed := a.createTag(fmt.Sprintf(`{"name":"Listed","color":"red","scope":"list","timelines":[%q]}`, named.ID))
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
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	m := a.send("/api/v1", `{"text":"tagged"}`)
	revision := a.catalog().Revision
	for _, scope := range []string{"read", "read_write"} {
		token := a.issue(scope)
		a.callAs(token, "GET", tagsPath, "", 200)
		a.callAs(token, "GET", tagsPath+"/"+x.ID+"/usage", "", 200)
		a.callAs(token, "POST", tagsPath, `{"name":"Token tag","color":"red","scope":"all"}`, 403)
		a.callAs(token, "PATCH", tagsPath+"/"+x.ID, fmt.Sprintf(`{"expected_revision":%q,"name":"Renamed"}`, revision), 403)
		a.callAs(token, "DELETE", tagsPath+"/"+x.ID, fmt.Sprintf(`{"expected_revision":%q}`, revision), 403)
		want := 403
		if scope == "read_write" {
			want = 200
		}
		a.callAs(token, "POST", scopeBase(defaultTimelineID)+"/messages/tags", tagBody([]string{m.ID}, []string{x.ID}, nil), want)
	}
	if c := a.catalog(); c.Revision != revision || len(c.Tags) != 1 || c.Tags[0].Name != "X" {
		t.Fatalf("a token changed the catalog: %+v", c)
	}
	for _, credential := range []string{"", "not-a-credential"} {
		a.callAs(credential, "GET", tagsPath, "", 401)
	}
}
