// Not setTimeout: browsers slow it down to once a second in background tabs.
function nextTask() {
  return new Promise((resolve) => {
    const channel = new MessageChannel();
    channel.port1.onmessage = () => { channel.port1.close(); resolve(); };
    channel.port2.postMessage(0);
  });
}

const BUDGET_MS = 50;

/**
 * For long loops: `await breathe()` lets the browser handle clicks and scrolling
 * once the loop has been busy for a while. Otherwise a document with hundreds of
 * diagrams freezes the page until the last one is drawn.
 */
export function createBreather() {
  let since = performance.now();
  return async () => {
    if (performance.now() - since < BUDGET_MS) return;
    await nextTask();
    since = performance.now();
  };
}
