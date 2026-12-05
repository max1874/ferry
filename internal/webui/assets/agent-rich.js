// Shared presentation for posted text and live Agent text. The pinned Marked
// lexer owns Markdown grammar; Ferry owns every DOM node, link and preview.
// No parser HTML is inserted. Source text remains authoritative for editing,
// copying, forwarding, search and export.
const MAX_MARKDOWN_BYTES = 64 * 1024;
const MAX_MARKDOWN_DEPTH = 64;
const MAX_MARKDOWN_NODES = 8192;

function messageMarkdownTokens(raw) {
  if (typeof raw !== 'string' || raw.length > MAX_MARKDOWN_BYTES ||
      new TextEncoder().encode(raw).length > MAX_MARKDOWN_BYTES) return null;
  try {
    const lexer = new marked.Lexer({gfm:true, breaks:true});
    // Bound recursive lexer calls before a pathological source reaches the JS
    // stack limit. The separate token budget bounds DOM work after parsing.
    let parsingDepth = 0;
    for (const method of ['blockTokens', 'inlineTokens']) {
      const parse = lexer[method];
      lexer[method] = function(...args) {
        if (++parsingDepth > MAX_MARKDOWN_DEPTH) throw new RangeError('Markdown nesting limit');
        try { return parse.apply(this, args); } finally { parsingDepth--; }
      };
    }
    const tokens = lexer.lex(raw), pending = tokens.map(token => [token, 1]);
    let count = 0;
    while (pending.length) {
      const [token, depth] = pending.pop();
      if (++count > MAX_MARKDOWN_NODES || depth > MAX_MARKDOWN_DEPTH) return null;
      for (const child of token.tokens || []) pending.push([child, depth + 1]);
      for (const child of token.items || []) pending.push([child, depth + 1]);
      for (const cell of Array.isArray(token.header) ? token.header : []) pending.push([cell, depth + 1]);
      for (const row of token.rows || []) for (const cell of row) pending.push([cell, depth + 1]);
    }
    return tokens;
  } catch {
    // Preserve the complete source on a parser failure, without links or fetches.
    return null;
  }
}

// Marked leaves named references encoded, and decodes some numeric references.
// Decode each source reference exactly once. Only one syntactically bounded
// entity (never a tag, attribute, source string or parser HTML) reaches this
// disconnected RCDATA element. Its result is always inserted as plain text.
let markdownEntityHolder;
function markdownEntities(value) {
  return value.replace(/&(?:#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|[A-Za-z][A-Za-z0-9]{1,31});/g, entity => {
    const holder = markdownEntityHolder ||= document.createElement('textarea');
    holder.innerHTML = entity;
    // A complete HTML named reference decodes to one or two code points.
    // Reject legacy partial matches such as &notit; -> [not]it;: CommonMark
    // requires the entire name and its semicolon to be a recognized reference.
    return Array.from(holder.value).length <= 2 ? holder.value : entity;
  });
}

function markdownText(token) {
  return token.type === 'text' ? markdownEntities(token.raw ?? token.text ?? '') : token.text || '';
}

class FerryMessageText extends HTMLElement {
  formatAnswer(raw) {
    this.sourceText = raw;
    const tokens = messageMarkdownTokens(raw);
    if (!tokens) { this.replaceChildren(document.createTextNode(raw)); return null; }
    const root = document.createElement('div'); root.className = 'message-markdown';
    const links = new Map();
    let indentation = 0;
    const element = (tag, parent, text) => {
      const node = document.createElement(tag);
      if (text !== undefined) node.textContent = text;
      parent.append(node); return node;
    };
    const safeDestination = token => {
      const href = markdownEntities(token.href || '');
      return href.length <= MAX_LINK_TOKEN ? describeWebLink(href) : null;
    };
    const imageLabel = tokens => (tokens || []).map(token => {
      if (token.tokens) return imageLabel(token.tokens);
      if (token.type === 'br') return ' ';
      return markdownText(token);
    }).join('');
    const hasImage = tokens => (tokens || []).some(token => token.type === 'image' || token.tokens && hasImage(token.tokens));

    function paint(parent, tokens, {tight = false, inLink = false} = {}) {
      for (const token of tokens) {
        switch (token.type) {
          case 'space': case 'def': break;
          case 'paragraph':
            paint(tight ? parent : element('p', parent), token.tokens, {inLink}); break;
          case 'text':
            if (token.tokens) {
              paint(tight ? parent : element('p', parent), token.tokens, {inLink});
            } else parent.append(markdownText(token));
            break;
          case 'escape': parent.append(token.text); break;
          case 'heading':
            paint(element('h' + token.depth, parent), token.tokens, {inLink}); break;
          case 'strong': case 'em': case 'del':
            paint(element(token.type, parent), token.tokens, {inLink}); break;
          case 'codespan': element('code', parent, token.text); break;
          case 'code': element('code', element('pre', parent), token.text); break;
          case 'br': element('br', parent); parent.append('\n'); break;
          case 'hr': element('hr', parent); break;
          case 'blockquote': {
            const quote = element('blockquote', parent);
            if (indentation >= 4) quote.className = 'markdown-deep';
            indentation++; paint(quote, token.tokens); indentation--;
            break;
          }
          case 'list': {
            const list = element(token.ordered ? 'ol' : 'ul', parent);
            if (token.ordered) list.start = token.start;
            if (indentation >= 4) list.className = 'markdown-deep';
            indentation++;
            for (const item of token.items) {
              const li = element('li', list);
              if (item.task) li.className = 'markdown-task';
              paint(li, item.tokens, {tight:!token.loose});
            }
            indentation--;
            break;
          }
          case 'checkbox': {
            const checkbox = element('input', parent);
            checkbox.type = 'checkbox'; checkbox.disabled = true; checkbox.checked = token.checked;
            checkbox.setAttribute('aria-label', token.checked ? 'Completed task' : 'Incomplete task');
            parent.append(' ');
            break;
          }
          case 'table': {
            const wrap = element('div', parent); wrap.className = 'markdown-table';
            const table = element('table', wrap), head = element('thead', table), body = element('tbody', table);
            const row = (parent, cells, tag) => {
              const tr = element('tr', parent);
              cells.forEach((cell, i) => {
                const td = element(tag, tr);
                if (['left', 'center', 'right'].includes(token.align[i])) td.style.textAlign = token.align[i];
                paint(td, cell.tokens, {inLink});
              });
            };
            row(head, token.header, 'th');
            for (const cells of token.rows) row(body, cells, 'td');
            break;
          }
          case 'link': {
            const link = safeDestination(token);
            if (!link || inLink) { paint(parent, token.tokens, {inLink}); break; }
            const anchor = webAnchor(link.href, '');
            anchor.title = link.href;
            parent.append(anchor); paint(anchor, token.tokens, {inLink:true});
            // Images never authorize generated cards, including an image inside a link.
            if (!hasImage(token.tokens) && !links.has(link.href)) links.set(link.href, anchor);
            break;
          }
          case 'image': {
            const label = imageLabel(token.tokens) || token.text || 'Image', link = safeDestination(token);
            const placeholder = element('span', parent); placeholder.className = 'markdown-image';
            placeholder.append('Image: ');
            if (link && !inLink) {
              const anchor = webAnchor(link.href, label); anchor.title = link.href;
              placeholder.append(anchor);
            } else placeholder.append(label);
            break;
          }
          case 'html': {
            // Keep the exact HTML source visible and inactive, even script,
            // form, iframe, event attributes or a block containing Markdown.
            const literal = element(token.block ? 'div' : 'span', parent, token.raw);
            literal.className = 'markdown-literal-html';
            break;
          }
          default: throw new Error('Unsupported Markdown token');
        }
      }
    }
    try {
      paint(root, tokens);
      // Count the actual presentation too: tables, checkboxes and placeholders
      // can create more DOM nodes than the parser's token count.
      const walker = document.createTreeWalker(root, NodeFilter.SHOW_ALL);
      let count = 1;
      while (walker.nextNode()) if (++count > MAX_MARKDOWN_NODES) throw new RangeError('Markdown node limit');
      this.replaceChildren(root);
      return links;
    } catch {
      this.replaceChildren(document.createTextNode(raw));
      return null;
    }
  }

  showSourceForSelection(raw) {
    const rich = this.querySelector('.message-markdown');
    if (!rich) return;
    const source = document.createTextNode(raw);
    this.replaceChildren(source);
    this.closest('article').addEventListener('blur', () => {
      // An edit or repaint supersedes both the source and our old projection.
      if (source.parentNode === this) this.replaceChildren(rich);
    }, {once:true});
  }
}
customElements.define('ferry-message-text', FerryMessageText);
// Live Agent blocks keep their existing element name and the same renderer.
customElements.define('ferry-agent-text', class extends FerryMessageText {});
