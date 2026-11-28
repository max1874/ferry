// A display projection, not a Markdown transport. renderMessageLinks has already
// painted address-only text; reuse those exact anchors, never infer a destination
// from a label or create a preview. On budget overflow leave that DOM untouched.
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
