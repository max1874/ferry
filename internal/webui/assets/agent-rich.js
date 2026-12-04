// A display projection, not a Markdown transport. renderMessageLinks has already
// painted the text and its link anchors; reuse those exact anchors, never infer a
// destination from a label or add a link. A link card belongs to its anchor: an
// address shown as code is not a link and loads no card. On budget overflow leave
// that DOM untouched.
class FerryAgentText extends HTMLElement {
  formatAnswer(raw) {
    if (raw.length > MAX_LINK_TEXT) return;
    // Keep separators for source offsets (including CRLF). Bound block and inline
    // work independently; no recursive block parsing or delimiter backtracking.
    const maxLines = 512, maxRuns = 512;
    const lines = raw.split(/(\r\n|\r|\n)/, 2 * maxLines);
    if (lines.length === 2 * maxLines) return;
    let runs = 0;
    for (const _ of raw.matchAll(/`+|\*+|_+/g)) if (++runs > maxRuns) return;

    const links = [];
    let offset = 0;
    for (const node of this.childNodes) {
      const end = offset + node.textContent.length;
      if (node.nodeName === 'A') links.push({start:offset, end, node});
      offset = end;
    }

    const root = document.createElement('div'); root.className = 'agent-rich';
    let block, fence, codeLines, at = 0, linkIndex = 0;
    function add(tag) {
      block = document.createElement(tag); root.append(block); return block;
    }
    function inline(parent, text, start) {
      while (links[linkIndex]?.end <= start) linkIndex++;
      const spans = FerryAgentText.codeSpans(text);
      while (links[linkIndex]?.start < start + text.length) {
        const link = links[linkIndex++], a = link.start - start, b = link.end - start;
        if (a >= 0 && b <= text.length) spans.push({start:a, end:b, node:link.node});
      }
      // The earlier token owns its contents: a URL inside code is inert,
      // punctuation inside a URL isn't markup. Never clip a navigation target.
      const protectedSpans = [];
      for (const span of spans.sort((a,b) => a.start - b.start)) {
        if (!protectedSpans.length || protectedSpans.at(-1).end <= span.start) protectedSpans.push(span);
      }
      FerryAgentText.inline(parent, text, protectedSpans);
    }
    const closeFence = () => { block.firstChild.textContent = codeLines.join('\n'); block = fence = codeLines = null; };
    for (let i = 0; i < lines.length; i += 2) {
      const line = lines[i], start = at; at += line.length + (lines[i + 1]?.length || 0);
      if (fence) {
        const end = /^ {0,3}(`+|~+)[ \t]*$/.exec(line)?.[1];
        if (end && end[0] === fence[0] && end.length >= fence.length) closeFence();
        else codeLines.push(line);
        continue;
      }
      const opening = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line);
      fence = opening && (opening[1][0] === '~' || !opening[2].includes('`')) && opening[1];
      if (fence) { add('pre').append(document.createElement('code')); codeLines = []; continue; }
      if (!line.trim()) { block = null; continue; }
      // A pipe table: a header row, a delimiter row with the same number of cells,
      // then body rows until a blank line or a line without a cell separator.
      const header = line.includes('|') && FerryAgentText.cells(line);
      const delimiter = header && i + 2 < lines.length && FerryAgentText.cells(lines[i + 2]);
      const aligns = delimiter && delimiter.length === header.length &&
        delimiter.map(([a, b]) => /^:?-+:?$/.exec(lines[i + 2].slice(a, b))?.[0]);
      if (aligns && aligns.every(Boolean)) {
        const wrap = add('div'), table = document.createElement('table'), head = document.createElement('thead'), body = document.createElement('tbody');
        wrap.className = 'agent-table'; table.append(head, body); wrap.append(table);
        const align = aligns.map(d => d.endsWith(':') ? (d.startsWith(':') ? 'center' : 'right') : d.startsWith(':') ? 'left' : '');
        const row = (section, text, ranges, from, tag) => {
          const tr = document.createElement('tr'); section.append(tr);
          for (let c = 0; c < align.length; c++) {
            const cell = document.createElement(tag); tr.append(cell);
            if (align[c]) cell.style.textAlign = align[c];
            const r = ranges[c]; // Missing cells stay empty; extra cells are ignored.
            if (r && r[1] > r[0]) inline(cell, text.slice(r[0], r[1]), from + r[0]);
          }
        };
        row(head, line, header, start, 'th');
        at += lines[i + 2].length + (lines[i + 3]?.length || 0); i += 2;
        while (i + 2 < lines.length) {
          const next = lines[i + 2], cells = next.trim() && next.includes('|') && FerryAgentText.cells(next);
          if (!cells) break;
          const from = at; at += next.length + (lines[i + 3]?.length || 0); i += 2;
          row(body, next, cells, from, 'td');
        }
        block = null; continue;
      }
      const head = /^ {0,3}(#{1,6})[ \t]+/.exec(line);
      const list = /^ {0,3}(?:([-*+])|(\d{1,9})[.)])[ \t]+/.exec(line);
      const quote = /^ {0,3}>[ \t]?/.exec(line);
      const prefix = (head || list || quote)?.[0].length || 0;
      let parent;
      if (head) parent = add('h' + head[1].length);
      else if (list) {
        const tag = list[1] ? 'ul' : 'ol';
        if (block?.localName !== tag) { add(tag); if (list[2]) block.start = Number(list[2]); }
        parent = document.createElement('li'); block.append(parent);
      } else {
        const tag = quote ? 'blockquote' : 'p';
        if (block?.localName === tag) block.append('\n'); else add(tag);
        parent = block;
      }
      inline(parent, line.slice(prefix), start + prefix);
    }
    if (fence) closeFence(); // Like a fenced block at EOF: never interpret its contents.
    this.replaceChildren(root);
  }

  showSourceForSelection(raw) {
    const rich = this.querySelector('.agent-rich');
    if (!rich) return;
    const source = document.createTextNode(raw);
    this.replaceChildren(source);
    this.closest('article').addEventListener('blur', () => {
      // An edit or repaint supersedes both the source and our old projection.
      if (source.parentNode === this) this.replaceChildren(rich);
    }, {once:true});
  }

  // Cell [start, end) offsets of one pipe-table row, trimmed, at most 64. A pipe
  // inside a code span or escaped as \| is cell text, not a separator.
  static cells(line) {
    const bounds = []; let from = 0;
    for (let i = 0; i < line.length; i++) {
      const ch = line[i];
      if (ch === '\\') { i++; continue; }
      if (ch === '`') {
        const run = /^`+/.exec(line.slice(i))[0], close = line.indexOf(run, i + run.length);
        if (close > 0) i = close + run.length - 1; else i += run.length - 1;
        continue;
      }
      if (ch === '|') { bounds.push([from, i]); from = i + 1; }
    }
    bounds.push([from, line.length]);
    const trim = ([a, b]) => { while (a < b && /\s/.test(line[a])) a++; while (b > a && /\s/.test(line[b - 1])) b--; return [a, b]; };
    let cells = bounds.map(trim);
    if (cells.length > 1 && cells[0][0] === cells[0][1] && !line.slice(0, bounds[0][1]).trim()) cells = cells.slice(1);
    if (cells.length > 1 && cells.at(-1)[0] === cells.at(-1)[1] && !line.slice(bounds.at(-1)[0]).trim()) cells = cells.slice(0, -1);
    return cells.length && cells.length <= 64 ? cells : false;
  }

  // Pair equal-length backtick runs. Looking up the next match from the right
  // also handles an unmatched opener followed by valid, shorter code spans.
  static codeSpans(text) {
    const ticks = [...text.matchAll(/`+/g)], next = new Map(), spans = [];
    for (let i = ticks.length - 1; i >= 0; --i) {
      const n = ticks[i][0].length; ticks[i].close = next.get(n); next.set(n, i);
    }
    for (let i = 0; i < ticks.length; i++) {
      const open = ticks[i];
      if (open.close === undefined) continue;
      i = open.close;
      const close = ticks[i], node = document.createElement('code');
      node.textContent = text.slice(open.index + open[0].length, close.index);
      spans.push({start:open.index, end:close.index + close[0].length, node});
    }
    return spans;
  }

  static inline(parent, text, spans) {
    const stack = [], pairs = [];
    let i = 0;
    for (const m of text.matchAll(/\*+|_+/g)) {
      const marker = m[0], start = m.index, end = start + marker.length;
      while (i < spans.length && spans[i].end <= start) i++;
      if (marker.length > 2 || (spans[i] && end > spans[i].start)) continue;
      const prev = text[start - 1], after = text[end];
      // Whole-word edges, not arbitrary punctuation inside paths/identifiers.
      // In particular, don't turn __init__.py or my_file_name into emphasis.
      const opens = (!prev || /[\s(\["'“‘]/.test(prev)) && after && !/\s/.test(after);
      const closes = prev && !/\s/.test(prev) && (!after || /[\s)\],:;!?'"。”’*_]/.test(after) ||
        after === '.' && !/[\p{L}\p{N}_]/u.test(text[end + 1] || ''));
      const index = stack.findIndex(open => open.marker === marker);
      if (closes && index >= 0) {
        const open = stack[index]; stack.length = index; // Leave unmatched inner markers literal.
        pairs.push({...open, tag:marker.length === 2 ? 'strong' : 'em'}, {start, end, close:true});
      } else if (opens) {
        if (index >= 0) stack.splice(index, 1); // Nearest opener; at most four pending marker types.
        stack.push({start, end, marker});
      }
    }
    let at = 0;
    for (const t of spans.concat(pairs).sort((a,b) => a.start - b.start)) {
      if (t.start > at) parent.append(text.slice(at, t.start));
      if (t.node) parent.append(t.node);
      else if (t.close) parent = parent.parentElement;
      else { const el = document.createElement(t.tag); parent.append(el); parent = el; }
      at = t.end;
    }
    if (at < text.length) parent.append(text.slice(at));
  }
}
customElements.define('ferry-agent-text', FerryAgentText);
