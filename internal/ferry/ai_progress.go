package ferry

import (
	"bytes"
	"cmp"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

// Live progress is a display channel beside a claimed turn, not a publication.
// It exists only in this process: never in the database, history, search,
// exports or backups, and a restart loses it. The database stays the authority:
// a draft is shown only while its job is still claimed, and a job that left
// claimed (published or not) can never become a draft again.
const (
	aiProgressMaxBlocks   = 64
	aiProgressMaxField    = 32 << 10
	aiProgressMaxStrings  = 256 << 10
	aiProgressMaxName     = 128
	aiProgressMaxSequence = 1<<53 - 1
	// Turns are serialized by the queue; a few entries cover a working turn
	// plus recently completed ones.
	aiProgressMaxEntries  = 8
	aiProgressMaxBuried   = 256
	aiProgressRetention   = 120 * time.Second
	aiProgressBuriedFor   = 10 * time.Minute
	aiProgressDefaultWait = 25 * time.Second
)

// Exactly one of the two shapes: {type:"thinking"|"text", text} or
// {type:"tool", name, input, [output], status}. Pointers keep empty strings.
type aiProgressBlock struct {
	Type   string  `json:"type"`
	Text   *string `json:"text,omitempty"`
	Name   *string `json:"name,omitempty"`
	Input  *string `json:"input,omitempty"`
	Output *string `json:"output,omitempty"`
	Status string  `json:"status,omitempty"`
}

type aiProgressUpdate struct {
	Client, Generation, ID, Lease string
	Sequence                      int64
	Blocks                        []aiProgressBlock
}

func aiProgressString(dst **string) func(*json.Decoder) error {
	return func(d *json.Decoder) error {
		var s strictString
		if err := d.Decode(&s); err != nil {
			return err
		}
		v := string(s)
		*dst = &v
		return nil
	}
}

func parseAIProgressBlock(raw json.RawMessage) (aiProgressBlock, error) {
	var b aiProgressBlock
	var keys map[string]json.RawMessage
	var kind strictString
	if json.Unmarshal(raw, &keys) != nil || json.Unmarshal(keys["type"], &kind) != nil {
		return b, ErrInvalid
	}
	fields := aiFields{"type": aiString(&b.Type)}
	switch kind {
	case "thinking", "text":
		fields["text"] = aiProgressString(&b.Text)
	case "tool":
		fields["name"] = aiProgressString(&b.Name)
		fields["input"] = aiProgressString(&b.Input)
		fields["status"] = aiString(&b.Status)
		if _, ok := keys["output"]; ok {
			fields["output"] = aiProgressString(&b.Output)
		}
	default:
		return b, ErrInvalid
	}
	if decodeStrictObject(bytes.NewReader(raw), fields) != nil {
		return b, ErrInvalid
	}
	if b.Type == "tool" {
		name := *b.Name
		if b.Status != "running" && b.Status != "done" && b.Status != "error" ||
			name == "" || len(name) > aiProgressMaxName || strings.ContainsFunc(name, unicode.IsControl) {
			return b, ErrInvalid
		}
	}
	return b, nil
}

func parseAIProgressBlocks(raws []json.RawMessage) ([]aiProgressBlock, error) {
	if len(raws) > aiProgressMaxBlocks {
		return nil, fmt.Errorf("%w: at most %d progress blocks", ErrInvalid, aiProgressMaxBlocks)
	}
	blocks := make([]aiProgressBlock, 0, len(raws))
	total := 0
	for _, raw := range raws {
		b, err := parseAIProgressBlock(raw)
		if err != nil {
			return nil, err
		}
		for _, s := range []*string{b.Text, b.Name, b.Input, b.Output} {
			if s == nil {
				continue
			}
			// Everyone who can open the managed timeline sees these strings.
			if len(*s) > aiProgressMaxField || !utf8.ValidString(*s) || integrationTokenInName.MatchString(*s) {
				return nil, fmt.Errorf("%w: progress strings must be valid UTF-8, at most %d bytes and free of integration credentials", ErrInvalid, aiProgressMaxField)
			}
			total += len(*s)
		}
		blocks = append(blocks, b)
	}
	if total > aiProgressMaxStrings {
		return nil, fmt.Errorf("%w: progress strings exceed %d bytes in total", ErrInvalid, aiProgressMaxStrings)
	}
	return blocks, nil
}

func (p aiProgressUpdate) valid() bool {
	return validID(p.Client) && validID(p.Generation) && validID(p.ID) && validID(p.Lease) &&
		p.Sequence >= 1 && p.Sequence <= aiProgressMaxSequence
}

// Caller holds the writer reservation and has revalidated the exact bridge
// bearer. Check, do not renew: progress never moves the heartbeat, lease or state.
func (s *Store) aiProgressGrant(ctx context.Context, tx *sql.Tx, timeline, generation string, p aiProgressUpdate) (string, error) {
	if p.Generation != generation {
		return "", errAIStale
	}
	if err := aiCurrentClient(ctx, tx, generation, p.Client); err != nil {
		return "", err
	}
	var source, owner string
	err := tx.QueryRowContext(ctx, `SELECT j.source,j.owner FROM ai_jobs j JOIN ai_valid_sources v ON v.id=j.id
	 WHERE j.id=? AND j.timeline=? AND j.generation=? AND j.lease=? AND j.client=? AND j.state='claimed' AND j.lane='turn'`,
		p.ID, timeline, generation, p.Lease, p.Client).Scan(&source, &owner)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && !s.aiOperators.allows(owner)) {
		return "", errAIStale
	}
	return source, err
}

type aiProgressEntry struct {
	job, source, generation string
	order                   uint64
	sequence                int64
	blocks                  []aiProgressBlock // replaced wholesale, never mutated
	done                    bool
	message                 string
	completedAt             time.Time
}

type aiProgressTimeline struct {
	revision int64
	entries  map[string]*aiProgressEntry
}

// One hub per server process. Revisions come from a hub-wide counter, so an
// equal (epoch, revision) pair always denotes the same timeline state.
type aiProgressHub struct {
	mu        sync.Mutex
	now       func() time.Time
	epoch     string
	counter   int64
	order     uint64
	changed   chan struct{} // closed and replaced on every change
	timelines map[string]*aiProgressTimeline
	buried    map[string]time.Time // jobs that left claimed: never a draft again
}

func newAIProgressHub(now func() time.Time) *aiProgressHub {
	epoch, err := newID()
	if err != nil {
		panic(err)
	}
	return &aiProgressHub{now: now, epoch: epoch, changed: make(chan struct{}),
		timelines: make(map[string]*aiProgressTimeline), buried: make(map[string]time.Time)}
}

// The methods below without a lock require h.mu.
func (h *aiProgressHub) broadcast() {
	close(h.changed)
	h.changed = make(chan struct{})
}

func (h *aiProgressHub) bump(t *aiProgressTimeline) {
	h.counter++
	t.revision = h.counter
	h.broadcast()
}

func (h *aiProgressHub) bury(job string, now time.Time) {
	h.buried[job] = now.Add(aiProgressBuriedFor)
	for len(h.buried) > aiProgressMaxBuried {
		var oldest string
		for id, until := range h.buried {
			if oldest == "" || until.Before(h.buried[oldest]) {
				oldest = id
			}
		}
		delete(h.buried, oldest)
	}
}

// Only one managed timeline exists at a time; any other is a leftover from a
// previous binding and can never be read again under its old generation.
func (h *aiProgressHub) sweep(now time.Time, current string) {
	for id, until := range h.buried {
		if !now.Before(until) {
			delete(h.buried, id)
		}
	}
	for id, t := range h.timelines {
		if id != current {
			delete(h.timelines, id)
			h.broadcast()
			continue
		}
		expired := false
		for job, e := range t.entries {
			if e.done && !now.Before(e.completedAt.Add(aiProgressRetention)) {
				delete(t.entries, job)
				expired = true
			}
		}
		if expired {
			h.bump(t)
		}
	}
}

func (h *aiProgressHub) dropGeneration(t *aiProgressTimeline, generation string) bool {
	dropped := false
	for job, e := range t.entries {
		if e.generation != generation {
			delete(t.entries, job)
			dropped = true
		}
	}
	return dropped
}

func (h *aiProgressHub) evict(t *aiProgressTimeline) {
	var victim *aiProgressEntry
	for _, e := range t.entries {
		if victim == nil || (e.done && !victim.done) || (e.done == victim.done && e.order < victim.order) {
			victim = e
		}
	}
	delete(t.entries, victim.job)
}

type aiProgressTarget struct{ timeline, generation, source string }

// Store a newer snapshot for a job whose claim was just verified. Report false
// if the job already left claimed meanwhile, so a late request cannot revive it.
func (h *aiProgressHub) put(target aiProgressTarget, job string, sequence int64, blocks []aiProgressBlock) (int64, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.now()
	h.sweep(now, target.timeline)
	if _, gone := h.buried[job]; gone {
		return 0, false
	}
	t := h.timelines[target.timeline]
	if t == nil {
		t = &aiProgressTimeline{entries: make(map[string]*aiProgressEntry)}
		h.timelines[target.timeline] = t
	}
	dirty := h.dropGeneration(t, target.generation)
	e := t.entries[job]
	if e == nil {
		if len(t.entries) >= aiProgressMaxEntries {
			h.evict(t)
		}
		h.order++
		e = &aiProgressEntry{job: job, source: target.source, generation: target.generation, order: h.order}
		t.entries[job] = e
	}
	if sequence > e.sequence {
		e.sequence, e.blocks = sequence, blocks
		dirty = true
	}
	if dirty {
		h.bump(t)
	}
	return e.sequence, true
}

// Called after a publication committed. The read path reaches the same state
// from the database if a reader reconciles first.
func (h *aiProgressHub) complete(timeline, generation, job, message string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.now()
	h.sweep(now, timeline)
	h.bury(job, now)
	t := h.timelines[timeline]
	if t == nil {
		return
	}
	if e := t.entries[job]; e != nil && !e.done && e.generation == generation {
		e.done, e.message, e.completedAt = true, message, now
		h.bump(t)
	}
}

func (h *aiProgressHub) forget(timeline string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if t := h.timelines[timeline]; t != nil && len(t.entries) > 0 {
		clear(t.entries)
		h.bump(t)
	}
}

func (h *aiProgressHub) working(timeline string) []string {
	h.mu.Lock()
	defer h.mu.Unlock()
	var jobs []string
	if t := h.timelines[timeline]; t != nil {
		for job, e := range t.entries {
			if !e.done {
				jobs = append(jobs, job)
			}
		}
	}
	return jobs
}

func (h *aiProgressHub) revision(timeline string) (int64, chan struct{}) {
	h.mu.Lock()
	defer h.mu.Unlock()
	var revision int64
	if t := h.timelines[timeline]; t != nil {
		revision = t.revision
	}
	return revision, h.changed
}

// Hold no database transaction here. Stop on change, timeout or cancellation.
func (h *aiProgressHub) wait(ctx context.Context, timeline string, revision int64, d time.Duration) {
	timer := time.NewTimer(d)
	defer timer.Stop()
	for {
		current, changed := h.revision(timeline)
		if current != revision {
			return
		}
		select {
		case <-changed:
		case <-timer.C:
			return
		case <-ctx.Done():
			return
		}
	}
}

type aiProgressJobState struct {
	live  bool
	reply string
}

type aiProgressTurn struct {
	Source   string            `json:"source"`
	State    string            `json:"state"`
	Message  string            `json:"message_id,omitempty"`
	Sequence int64             `json:"sequence"`
	Blocks   []aiProgressBlock `json:"blocks"`
}

type aiProgressView struct {
	Epoch    string           `json:"epoch"`
	Revision int64            `json:"revision"`
	Turns    []aiProgressTurn `json:"turns"`
}

// Apply database facts read after the authority check, then snapshot. Jobs
// stored after that read were verified as claimed by their own request.
func (h *aiProgressHub) reconcile(timeline, generation string, jobs map[string]aiProgressJobState) aiProgressView {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.now()
	h.sweep(now, timeline)
	view := aiProgressView{Epoch: h.epoch, Turns: []aiProgressTurn{}}
	t := h.timelines[timeline]
	if t == nil {
		return view
	}
	dirty := h.dropGeneration(t, generation)
	for job, e := range t.entries {
		state, checked := jobs[job]
		if e.done || !checked || state.live {
			continue
		}
		h.bury(job, now)
		if state.reply != "" {
			e.done, e.message, e.completedAt = true, state.reply, now
		} else {
			delete(t.entries, job)
		}
		dirty = true
	}
	if dirty {
		h.bump(t)
	}
	view.Revision = t.revision
	entries := make([]*aiProgressEntry, 0, len(t.entries))
	for _, e := range t.entries {
		entries = append(entries, e)
	}
	slices.SortFunc(entries, func(a, b *aiProgressEntry) int { return cmp.Compare(a.order, b.order) })
	for _, e := range entries {
		turn := aiProgressTurn{Source: e.source, State: "working", Sequence: e.sequence, Blocks: e.blocks}
		if e.done {
			turn.State, turn.Message = "completed", e.message
		}
		if turn.Blocks == nil {
			turn.Blocks = []aiProgressBlock{}
		}
		view.Turns = append(view.Turns, turn)
	}
	return view
}

func (s *server) aiProgressPost(w http.ResponseWriter, r *http.Request) {
	var p aiProgressUpdate
	var raws []json.RawMessage
	if !aiRead(w, r, aiFields{"client_id": aiString(&p.Client), "generation": aiString(&p.Generation), "id": aiString(&p.ID),
		"lease": aiString(&p.Lease), "sequence": aiValue(&p.Sequence), "blocks": aiValue(&raws)}, nil) {
		return
	}
	blocks, err := parseAIProgressBlocks(raws)
	if err == nil && !p.valid() {
		err = ErrInvalid
	}
	if err != nil {
		s.domainError(w, err)
		return
	}
	var target aiProgressTarget
	_, _, err = s.aiTransaction(r.Context(), true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		source, err := s.store.aiProgressGrant(ctx, tx, timeline, generation, p)
		target = aiProgressTarget{timeline, generation, source}
		return nil, 0, err
	})
	var sequence int64
	if err == nil {
		var stored bool
		if sequence, stored = s.aiProgress.put(target, p.ID, p.Sequence, blocks); !stored {
			err = errAIStale
		}
	}
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]int64{"sequence": sequence})
}

type aiProgressCursor struct {
	epoch string
	after int64
}

var aiProgressRevision = regexp.MustCompile(`^(0|[1-9][0-9]{0,18})$`)

func parseAIProgressCursor(raw string) (*aiProgressCursor, error) {
	query, err := url.ParseQuery(raw)
	if err != nil {
		return nil, err
	}
	if len(query) == 0 {
		return nil, nil
	}
	epoch, after := query["epoch"], query["after"]
	if len(query) != 2 || len(epoch) != 1 || len(after) != 1 || !validID(epoch[0]) || !aiProgressRevision.MatchString(after[0]) {
		return nil, ErrInvalid
	}
	revision, err := strconv.ParseInt(after[0], 10, 64)
	if err != nil {
		return nil, err
	}
	return &aiProgressCursor{epoch[0], revision}, nil
}

// A short read-only transaction: never hold the writer lock while waiting.
func (s *server) aiProgressState(ctx context.Context) (aiProgressView, error) {
	timeline := timelineID(ctx)
	jobs := s.aiProgress.working(timeline)
	tx, err := s.store.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return aiProgressView{}, err
	}
	defer tx.Rollback()
	generation, err := s.store.aiOperatorGrant(ctx, tx, timeline)
	if errors.Is(err, errAIDisabled) {
		s.aiProgress.forget(timeline)
	}
	if err != nil {
		return aiProgressView{}, err
	}
	states := make(map[string]aiProgressJobState, len(jobs))
	for _, job := range jobs {
		var state aiProgressJobState
		err := tx.QueryRowContext(ctx, `SELECT j.state='claimed' AND j.lane='turn' AND EXISTS(SELECT 1 FROM ai_clients c
		 WHERE c.client=j.client AND c.generation=j.generation AND c.`+aiFresh+`),coalesce(m.id,'')
		 FROM ai_jobs j LEFT JOIN messages m ON m.id=j.reply AND m.timeline_id=j.timeline AND m.history_starred IS NOT NULL
		 AND j.state IN ('completed','failed') WHERE j.id=? AND j.timeline=? AND j.generation=?`, job, timeline, generation).Scan(&state.live, &state.reply)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return aiProgressView{}, err
		}
		states[job] = state
	}
	if err := tx.Commit(); err != nil {
		return aiProgressView{}, err
	}
	return s.aiProgress.reconcile(timeline, generation, states), nil
}

func (s *server) aiProgressGet(w http.ResponseWriter, r *http.Request) {
	cursor, err := parseAIProgressCursor(r.URL.RawQuery)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "supply both epoch (32 lowercase hex) and after (a non-negative integer), or neither")
		return
	}
	ctx := r.Context()
	view, err := s.aiProgressState(ctx)
	if err == nil && cursor != nil && cursor.epoch == view.Epoch && cursor.after == view.Revision {
		s.aiProgress.wait(ctx, timelineID(ctx), view.Revision, s.progressWait)
		if ctx.Err() != nil {
			return
		}
		view, err = s.aiProgressState(ctx)
	}
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, view)
}

// Mark the draft completed only after commit, never for a refused or
// uncommitted publication.
func (s *server) aiPublishCommitted(ctx context.Context, p aiPublication, files ...aiStagedArtifact) (any, int, error) {
	var timeline, generation, id string
	body, status, err := s.aiTransaction(ctx, true, func(ctx context.Context, tx *sql.Tx, t, g string) (any, int, error) {
		var err error
		timeline, generation = t, g
		id, err = s.store.aiPublish(ctx, tx, t, g, p, files...)
		return map[string]string{"message_id": id}, 200, err
	})
	if err == nil {
		s.aiProgress.complete(timeline, generation, p.ID, id)
	}
	return body, status, err
}
