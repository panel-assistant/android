// Unnecessary-split assertion for setting rows. A setting row (`.frow`) is split when its control sits below
// its label; the split is unnecessary when the label's first line, the row's gap and the control at its natural
// width fit side by side in the row. The cut, overflow, overlap and reach checks all pass a stacked row, so only
// this one notices a row that stacks for no reason.
//
// `unnecessarySplits` is serialised into the page by Playwright, so it stays self-contained: no imports, no
// closures over module state. It looks in the document and every open shadow root, measures every visible row
// in one layout pass, widens only the split ones to their natural widths in a second pass, and restores each
// element's style attribute exactly. Panel Assistant keeps a byte-for-byte copy of this file, written by its
// sync-tokens.mjs, for its own browser layout test.
//
// A row whose control is a free-text field (text, password or search input, entity picker, text area) is not
// examined: such a field has no natural width and takes the whole row on a phone by design.
//
// Returns { rows, splits }: how many label-and-control rows it examined (zero means the page has none, or the
// selector no longer matches them), and one { key, text } per unnecessary split.
export function unnecessarySplits() {
  const roots = [document];
  for (let index = 0; index < roots.length; index += 1) {
    for (const node of roots[index].querySelectorAll('*')) if (node.shadowRoot) roots.push(node.shadowRoot);
  }
  const shown = (node) => {
    if (!node || node.closest('[hidden]')) return false;
    if (typeof node.checkVisibility === 'function' && !node.checkVisibility()) return false;
    const box = node.getBoundingClientRect();
    return box.width > 1 && box.height > 1;
  };
  const FREE_TEXT = ':scope>input:is([type=text],[type=password],[type=search]),:scope>.ha-entity-picker,textarea';
  const rows = [];
  for (const root of roots) {
    for (const row of root.querySelectorAll('.frow')) {
      const label = row.querySelector(':scope>.flabel');
      const control = row.querySelector(':scope>.fctl');
      // A free-text field has no natural width: it takes the whole row on a phone by design (info.css).
      if (!label || !control || control.querySelector(FREE_TEXT)) continue;
      // The title is the label's first line: its leading span where it has one, else the label's own text.
      const title = label.querySelector(':scope>span:first-child') || label;
      if (!shown(row) || !shown(title) || !shown(control)) continue;
      rows.push({ row, title, control });
    }
  }
  // Pass 1, one layout: which rows put the control under the title, and the room each row has.
  for (const entry of rows) {
    const titleBox = entry.title.getBoundingClientRect();
    const controlBox = entry.control.getBoundingClientRect();
    entry.split = controlBox.top >= titleBox.bottom - 2;
    if (!entry.split) continue;
    const style = getComputedStyle(entry.row);
    entry.room = entry.row.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
    entry.gap = parseFloat(style.columnGap) || 0;
  }
  // Pass 2, one layout: the title on one line and the control at its natural width, then restore exactly.
  const split = rows.filter((entry) => entry.split);
  const saved = split.map((entry) => [entry.title.getAttribute('style'), entry.control.getAttribute('style')]);
  for (const entry of split) {
    for (const [name, value] of [['display', 'inline-block'], ['width', 'max-content'], ['max-width', 'none'], ['white-space', 'nowrap']]) entry.title.style.setProperty(name, value, 'important');
    for (const [name, value] of [['flex', 'none'], ['width', 'max-content'], ['max-width', 'none']]) entry.control.style.setProperty(name, value, 'important');
  }
  for (const entry of split) {
    entry.need = entry.title.getBoundingClientRect().width + entry.gap + entry.control.getBoundingClientRect().width;
  }
  split.forEach((entry, index) => {
    const [titleStyle, controlStyle] = saved[index];
    if (titleStyle === null) entry.title.removeAttribute('style'); else entry.title.setAttribute('style', titleStyle);
    if (controlStyle === null) entry.control.removeAttribute('style'); else entry.control.setAttribute('style', controlStyle);
  });
  const splits = split.filter((entry) => entry.need <= entry.room - 1).map((entry) => {
    const anchor = entry.row.id ? entry.row : entry.row.parentElement && entry.row.parentElement.closest('[id]');
    const text = (entry.title.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 60);
    return {
      key: `${anchor ? `#${anchor.id}` : ''}${entry.row.id ? '' : ` .frow “${text}”`}`.trim(),
      text: `${text}: needs ${Math.ceil(entry.need)} of ${Math.floor(entry.room)} px but its control is under it`,
    };
  });
  return { rows: rows.length, splits };
}
