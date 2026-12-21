// After this long the author's text is shown again, even if rendering is still going on.
const REVEAL_MS = 15000;

/**
 * Hides a source block and shows a quiet placeholder while it is being rendered,
 * so that raw source does not flash before the diagram.
 *
 * Bitbucket may move, replace or refill the block in the meantime. The result is
 * used only if the block is still on the page with the same source; otherwise the
 * block is released from `processed` so that the next pass can render it.
 *
 * done(el) puts the result in place of the block, fail(el) brings the source back
 * with the error under it, drop() only brings the source back.
 */
export function showPending(codeEl, source, processed) {
  const preEl = codeEl.parentElement;
  const box = document.createElement('div');
  box.className = 'markdownx-pending';
  box.setAttribute('role', 'status');
  const text = document.createElement('span');
  text.textContent = 'Rendering diagram…';
  box.appendChild(text);
  const display = preEl.style.display;
  preEl.style.display = 'none';
  preEl.after(box);

  const reveal = () => {
    box.remove();
    preEl.style.display = display;
  };
  const timer = setTimeout(reveal, REVEAL_MS);

  const isCurrent = () => preEl.isConnected && codeEl.parentElement === preEl
    && codeEl.textContent.trim() === source;

  // Always shows the source first; true if the result still belongs to this block.
  const release = () => {
    clearTimeout(timer);
    reveal();
    if (isCurrent()) return true;
    processed.delete(preEl);
    return false;
  };

  return {
    isCurrent,
    drop: release,
    /** The block is still on the page, but with other content: it needs one more pass. */
    needsAnotherPass: () => preEl.isConnected && !processed.has(preEl),
    done(el) { if (release()) preEl.replaceWith(el); },
    fail(el) { if (release()) preEl.after(el); },
  };
}

/** Marks and hides all new non-empty blocks. Empty ones are left for a later pass: they may be filled in. */
export function takeBlocks(codeBlocks, processed) {
  const blocks = [];
  for (const codeEl of codeBlocks) {
    const preEl = codeEl.parentElement;
    const source = codeEl.textContent.trim();
    if (!source || !preEl?.isConnected || processed.has(preEl)) continue;
    processed.add(preEl);
    blocks.push({ source, pending: showPending(codeEl, source, processed) });
  }
  return blocks;
}
