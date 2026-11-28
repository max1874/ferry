package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode"
)

// Waiting turns stay on ai_jobs. A collector stores only its offered verbs,
// immutable shared source IDs and CAS revisions, never a second prompt copy.
const aiQueueLimit = 16
const aiQueuePageSize = 4 // back, refresh, four items and pager

var aiQueueItemCommand = regexp.MustCompile(`^/queue (show|skip|keep|normal|priority) ([0-9a-f]{32}) (0|[1-9][0-9]{0,8})$`)
var aiQueuePageCommand = regexp.MustCompile(`^/queue page [1-4]$`)

func aiQueueCallback(cmd string) bool {
	return aiQueueItemCommand.MatchString(cmd) || aiQueuePageCommand.MatchString(cmd)
}

func migrateAIQueueControls(ctx context.Context, tx *sql.Tx) error {
	for _, col := range []struct{ name, decl string }{
		{"q_priority", "INTEGER NOT NULL DEFAULT 0 CHECK(q_priority IN (0,1))"},
		{"q_skip", "INTEGER NOT NULL DEFAULT 0 CHECK(q_skip IN (0,1))"},
		{"q_version", "INTEGER NOT NULL DEFAULT 0 CHECK(q_version BETWEEN 0 AND 999999999)"},
		{"q_grants", "TEXT"},
		{"q_effect", "TEXT"}, // applied verb/source/expected revision on the control's own receipt
	} {
		exists, err := columnExists(ctx, tx, "ai_jobs", col.name)
		if err != nil {
			return err
		}
		if !exists {
			if _, err := tx.ExecContext(ctx, "ALTER TABLE ai_jobs ADD COLUMN "+col.name+" "+col.decl); err != nil {
				return err
			}
		}
	}
	// Applies also to replacement keyboards. Only the initial leased result can
	// mint item callbacks. Replacing an old menu cannot rearm a spent snapshot.
	_, err := tx.ExecContext(ctx, `CREATE TRIGGER IF NOT EXISTS ai_queue_offered BEFORE INSERT ON ai_choices
	 WHEN NEW.kind='command' AND NEW.prompt GLOB '/queue *' AND NEW.prompt<>'/queue clear'
	 AND NOT EXISTS(SELECT 1 FROM ai_replies a JOIN ai_jobs j ON j.id=a.job, json_each(j.q_grants) g
	 WHERE a.message=NEW.message AND j.state='claimed' AND g.value=NEW.prompt)
	 BEGIN SELECT RAISE(ABORT,'not an offered waiting item control'); END;
	 CREATE TRIGGER IF NOT EXISTS ai_queue_no_aggregate BEFORE INSERT ON ai_choices
	 WHEN NEW.kind='command' AND NEW.prompt IN ('/next','/queue clear')
	 AND EXISTS(SELECT 1 FROM ai_replies a JOIN ai_jobs j ON j.id=a.job WHERE a.message=NEW.message AND j.q_grants IS NOT NULL)
	 BEGIN SELECT RAISE(ABORT,'aggregate queue operations require fresh intent'); END`)
	return err
}

type aiQueueItem struct {
	Source       string `json:"source"`
	Version      int    `json:"version"`
	Position     int    `json:"position"`
	Label        string `json:"label"`
	Priority     bool   `json:"priority"`
	Skipped      bool   `json:"skipped"`
	Continuation bool   `json:"continuation"`
}
type aiQueueSnapshot struct {
	SessionChangePending bool          `json:"session_change_pending,omitempty"`
	Page                 int           `json:"page"`
	Total                int           `json:"total"`
	Items                []aiQueueItem `json:"items"`
	Selected             string        `json:"selected,omitempty"`
	Stale                bool          `json:"stale,omitempty"`
}

// Do not spend a skipped receipt on a heartbeat, or while a control or turn
// has custody. It is cancellable/reversible until it actually reaches dispatch.
// A queued boundary could only have entered an empty queue. Only newer
// inspections can coexist; serve them while busy, not ahead of an idle switch.
func (s *Store) aiQueueHead(ctx context.Context, tx *sql.Tx, gen string, busy bool) (aiJob, string, error) {
	var j aiJob
	var owner, lane string
	for i := 0; i <= aiQueueLimit; i++ {
		var skip bool
		err := tx.QueryRowContext(ctx, `SELECT j.id,j.kind,CASE WHEN j.q_skip=1 THEN '' ELSE j.payload END,j.owner,j.lane,j.q_skip FROM ai_jobs j JOIN ai_valid_sources v ON j.id=v.id
		 WHERE j.generation=? AND j.state='queued' AND NOT EXISTS(SELECT 1 FROM ai_jobs WHERE generation=? AND state='claimed' AND lane<>'turn')
		 AND (j.lane='control' OR (?=0 AND NOT EXISTS(SELECT 1 FROM ai_jobs WHERE generation=? AND state='claimed')))
		 ORDER BY (j.lane='boundary') DESC,(j.lane='control') DESC,j.q_priority DESC,j.rowid LIMIT 1`, gen, gen, busy, gen).Scan(&j.ID, &j.Kind, &j.Text, &owner, &lane, &skip)
		if err != nil {
			return j, lane, err
		}
		if !s.aiOperators.allows(owner) {
			return j, lane, errAIStale
		}
		if !skip {
			return j, lane, nil
		}
		if lane != "turn" {
			return j, lane, errAIStale
		}
		if _, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state='cancelled',payload=NULL WHERE id=? AND state='queued' AND q_skip=1`, j.ID); err != nil {
			return j, lane, err
		}
	}
	return j, lane, errAICapacity
}

const aiWaitingFrom = ` FROM ai_jobs j JOIN ai_valid_sources v ON v.id=j.id JOIN messages m ON m.id=j.source
 WHERE j.timeline=? AND j.generation=? AND j.state='queued' AND j.lane='turn' `

// Both admission and claim recheck this grant under the same writer fence as
// aiConsume/aiNext. The origin reply itself can outlive its recalled source.
func (s *Store) aiQueueChoice(ctx context.Context, tx *sql.Tx, timeline, gen, origin, cmd string) error {
	var owner string
	err := tx.QueryRowContext(ctx, `SELECT j.owner FROM ai_replies a JOIN ai_jobs j ON j.id=a.job JOIN ai_valid_sources v ON v.id=j.id
	 JOIN ai_clients c ON c.client=j.client AND c.generation=j.generation, json_each(j.q_grants) g
	 WHERE a.message=? AND j.state='completed' AND j.timeline=? AND j.generation=? AND `+aiFresh+` AND g.value=?`, origin, timeline, gen, cmd).Scan(&owner)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && !s.aiOperators.allows(owner)) {
		return errAIStale
	}
	if err != nil {
		return err
	}
	if match := aiQueueItemCommand.FindStringSubmatch(cmd); match != nil {
		return s.aiQueueTarget(ctx, tx, timeline, gen, match)
	}
	return nil
}
func (s *Store) aiQueueTarget(ctx context.Context, tx *sql.Tx, timeline, gen string, match []string) error {
	var owner string
	err := tx.QueryRowContext(ctx, `SELECT j.owner`+aiWaitingFrom+` AND j.source=? AND j.q_version=?`, timeline, gen, match[2], match[3]).Scan(&owner)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && !s.aiOperators.allows(owner)) {
		return errAIStale
	}
	return err
}

func (s *Store) aiQueueClaim(ctx context.Context, tx *sql.Tx, r *aiClaimValue) error {
	cmd := r.Job.Text
	if cmd == "/next" {
		ready := 0
		rows, err := tx.QueryContext(ctx, `SELECT j.owner FROM ai_jobs j JOIN ai_valid_sources v ON v.id=j.id
		 WHERE j.generation=? AND j.state='queued' AND j.lane='turn' AND q_skip=0 LIMIT ?`, r.Generation, aiQueueLimit+1)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var owner string
			if err := rows.Scan(&owner); err != nil {
				return err
			}
			if !s.aiOperators.allows(owner) || ready == aiQueueLimit {
				return errAIStale
			}
			ready++
		}
		r.Ready = &ready
		return rows.Err()
	}
	if cmd != "/queue" && !aiQueueCallback(cmd) {
		return nil
	}
	var origin, timeline string
	view := &aiQueueSnapshot{Page: 1, Items: []aiQueueItem{}}
	if err := tx.QueryRowContext(ctx, `UPDATE ai_jobs SET q_grants='[]' WHERE id=? AND state='claimed'
	 RETURNING origin,timeline,? AND EXISTS(SELECT 1 FROM ai_jobs b WHERE b.generation=? AND b.lane='boundary' AND b.state IN ('queued','claimed'))`, r.Job.ID, r.ViewTickets, r.Generation).Scan(&origin, &timeline, &view.SessionChangePending); err != nil {
		return err
	}
	r.Queue, r.Job.Text = view, "/queue" // command is for presentation only; never executed by Pi
	if cmd != "/queue" {
		if err := s.aiQueueChoice(ctx, tx, timeline, r.Generation, origin, cmd); err != nil {
			if errors.Is(err, errAIStale) {
				view.Stale = true
				return nil
			}
			return err
		}
	}
	if aiQueuePageCommand.MatchString(cmd) {
		view.Page, _ = strconv.Atoi(cmd[len("/queue page "):])
	}
	if m := aiQueueItemCommand.FindStringSubmatch(cmd); m != nil {
		view.Selected = m[2]
		if m[1] != "show" {
			// The spent callback remains an idempotent job receipt. Update only
			// the chosen dimension and CAS version, never kind/lane or payload.
			res, err := tx.ExecContext(ctx, `UPDATE ai_jobs SET q_skip=CASE ? WHEN 'keep' THEN 0 WHEN 'skip' THEN 1 ELSE q_skip END,
			 q_priority=CASE ? WHEN 'normal' THEN 0 WHEN 'priority' THEN 1 ELSE q_priority END,q_version=q_version+1
			 WHERE source=? AND timeline=? AND generation=? AND lane='turn' AND state='queued' AND q_version=? AND q_version<999999999
			 AND (kind<>'command' OR ? IN ('skip','keep'))`, m[1], m[1], m[2], timeline, r.Generation, m[3], m[1])
			if err != nil {
				return err
			}
			n, err := res.RowsAffected()
			if err != nil {
				return err
			}
			if n != 1 {
				view.Stale = true
				return nil
			}
			if _, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET q_effect=? WHERE id=? AND state='claimed'`, cmd, r.Job.ID); err != nil {
				return err
			}
		}
	}
	return s.aiCollectQueue(ctx, tx, timeline, r.Generation, r.Job.ID, view)
}

func (s *Store) aiCollectQueue(ctx context.Context, tx *sql.Tx, timeline, gen, collector string, view *aiQueueSnapshot) error {
	// No job payload, origin menu, question values, session info, or hidden
	// history. Labels come only from the still-live *shared* source message.
	rows, err := tx.QueryContext(ctx, `SELECT j.source,j.q_version,j.owner,substr(m.text_body,1,513),j.q_priority,j.q_skip,j.kind='command'`+aiWaitingFrom+`
	 ORDER BY j.q_priority DESC,j.rowid LIMIT ?`, timeline, gen, aiQueueLimit+1)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var item aiQueueItem
		var owner string
		if err = rows.Scan(&item.Source, &item.Version, &owner, &item.Label, &item.Priority, &item.Skipped, &item.Continuation); err != nil {
			return err
		}
		if !s.aiOperators.allows(owner) {
			return errAIStale
		}
		view.Total++
		if view.Total > aiQueueLimit {
			return errAICapacity
		}
		item.Position = view.Total
		page := (item.Position-1)/aiQueuePageSize + 1
		if view.Selected != "" {
			if view.Selected != item.Source {
				continue
			}
			view.Page = page
		} else if page != view.Page {
			continue
		}
		chars := []rune(item.Label)
		if len(chars) > 512 {
			item.Label = string(chars[:512]) + "…"
		}
		item.Label = strings.TrimSpace(strings.Map(func(r rune) rune {
			if unicode.IsControl(r) || unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp) {
				return ' '
			}
			return r
		}, item.Label))
		if item.Label == "" {
			item.Label = "(No printable source preview)"
		}
		view.Items = append(view.Items, item)
	}
	if err = rows.Err(); err != nil {
		return err
	}
	grants := []string{}
	if (view.Page > 1 || view.Selected != "") && len(view.Items) == 0 {
		view.Stale = true
	}
	if !view.Stale {
		for _, it := range view.Items {
			verbs := []string{"show"}
			if view.Selected != "" {
				verbs = []string{"keep", "skip"}
				if !it.Continuation {
					verbs = append(verbs, "normal", "priority")
				}
			}
			for _, verb := range verbs {
				grants = append(grants, fmt.Sprintf("/queue %s %s %d", verb, it.Source, it.Version))
			}
		}
		if view.Selected != "" {
			grants = append(grants, fmt.Sprintf("/queue page %d", view.Page))
		} else {
			if view.Page > 1 {
				grants = append(grants, fmt.Sprintf("/queue page %d", view.Page-1))
			}
			if view.Page*aiQueuePageSize < view.Total {
				grants = append(grants, fmt.Sprintf("/queue page %d", view.Page+1))
			}
		}
	}
	raw, err := json.Marshal(grants)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET q_grants=? WHERE id=? AND state='claimed'`, string(raw), collector)
	return err
}

func (s *Store) aiQueuePublication(ctx context.Context, tx *sql.Tx, timeline, gen string, p *aiPublication) error {
	var raw sql.NullString
	if err := tx.QueryRowContext(ctx, `SELECT q_grants FROM ai_jobs WHERE id=?`, p.ID).Scan(&raw); err != nil {
		return err
	}
	var grants []string
	if raw.Valid {
		if err := json.Unmarshal([]byte(raw.String), &grants); err != nil {
			return err
		}
		// Older v2 presenters offered unfenced Clear/Next on a nonempty
		// snapshot. Keep the rest of that result rather than passing an old
		// aggregate intent to a different set of turns (or breaking its ACK).
		// Build fresh slices: the caller's original publication is immutable.
		var safe aiKeyboard
		for _, row := range p.Keyboard {
			var kept []aiOption
			for _, cell := range row {
				if cell.Command != "/queue clear" && cell.Command != "/next" {
					kept = append(kept, cell)
				}
			}
			if len(kept) > 0 {
				safe = append(safe, kept)
			}
		}
		p.Keyboard = safe
	}
	for _, row := range p.Keyboard {
		for _, cell := range row {
			if aiQueueCallback(cell.Command) && !slices.Contains(grants, cell.Command) {
				return fmt.Errorf("%w: not an offered waiting item control", ErrInvalid)
			}
		}
	}
	seen := map[string]bool{}
	for _, cmd := range grants {
		m := aiQueueItemCommand.FindStringSubmatch(cmd)
		if m == nil || seen[m[2]] {
			continue
		}
		seen[m[2]] = true
		if err := s.aiQueueTarget(ctx, tx, timeline, gen, m); err != nil {
			if !errors.Is(err, errAIStale) {
				return err
			}
			// The worker may already have rendered a recalled shared label.
			// Withhold both its text and keyboard, without losing the lease ACK.
			p.Text, p.Keyboard, p.Error = "Queue changed after claim. Open /queue to check its current state.", nil, true
			return nil
		}
	}
	return nil
}
