/**
 * Writes text to the clipboard with an automatic DOM fallback for non-HTTPS origins,
 * Element Plus dialog/drawer focus traps, backdrop-filter scroll containers, and iOS Safari.
 */
const OVERLAY_HOST_SELECTOR = '.el-dialog, .el-drawer, .el-message-box, dialog[open]';
const FOCUS_HOST_SELECTOR = '.el-dialog, .el-drawer, .el-message-box, dialog';

function isElementVisible(el: HTMLElement): boolean {
  if (el.getAttribute?.('aria-hidden') === 'true' || el.hidden) {
    return false;
  }
  const getStyle =
    typeof window !== 'undefined' && typeof window.getComputedStyle === 'function'
      ? (node: HTMLElement) => window.getComputedStyle(node)
      : null;
  let node: HTMLElement | null = el;
  while (node && node !== document.body) {
    const style = getStyle ? getStyle(node) : node.style;
    if (style?.display === 'none' || style?.visibility === 'hidden') {
      return false;
    }
    node = node.parentElement;
  }
  return true;
}

function fallbackCopyHost(): HTMLElement {
  const active = document.activeElement as HTMLElement | null;
  const dialogHost = active?.closest?.(FOCUS_HOST_SELECTOR);
  if (dialogHost instanceof HTMLElement && isElementVisible(dialogHost)) {
    return dialogHost;
  }
  if (typeof document.querySelectorAll === 'function') {
    const overlays = document.querySelectorAll(OVERLAY_HOST_SELECTOR);
    for (let index = overlays.length - 1; index >= 0; index -= 1) {
      const candidate = overlays[index];
      if (candidate instanceof HTMLElement && isElementVisible(candidate)) {
        return candidate;
      }
    }
  }
  return document.body;
}

function isIosTouchSafari(): boolean {
  if (typeof navigator === 'undefined') {
    return false;
  }
  const ua = navigator.userAgent || '';
  return (
    /iP(ad|hone|od)/i.test(ua) ||
    (navigator.platform === 'MacIntel' && (navigator.maxTouchPoints ?? 0) > 1)
  );
}

interface ScrollSnapshot {
  el: HTMLElement;
  top: number;
  left: number;
}

function captureScrollPositions(host: HTMLElement): ScrollSnapshot[] {
  const snapshots: ScrollSnapshot[] = [];
  let node: HTMLElement | null = host;
  while (node) {
    if (typeof node.scrollTop === 'number' && typeof node.scrollLeft === 'number') {
      snapshots.push({ el: node, top: node.scrollTop, left: node.scrollLeft });
    }
    node = node.parentElement;
  }
  return snapshots;
}

function execCommandCopy(text: string): boolean {
  const host = fallbackCopyHost();
  const scrollSnapshots = captureScrollPositions(host);
  const savedWindowX = typeof window !== 'undefined' ? window.scrollX ?? 0 : 0;
  const savedWindowY = typeof window !== 'undefined' ? window.scrollY ?? 0 : 0;

  const input = document.createElement('textarea');
  input.value = text;
  input.setAttribute('readonly', '');
  const hostTop =
    typeof host.getBoundingClientRect === 'function'
      ? Math.max(0, -host.getBoundingClientRect().top)
      : 0;
  input.style.cssText =
    `position:fixed;top:${hostTop}px;left:0;width:2em;height:2em;padding:0;border:0;outline:none;box-shadow:none;background:transparent;opacity:0;pointer-events:none;font-size:16px;`;
  host.appendChild(input);

  const active = document.activeElement as HTMLElement | null;
  const selection = document.getSelection();
  const savedRange =
    selection && selection.rangeCount > 0 ? selection.getRangeAt(0).cloneRange() : null;
  try {
    if (isIosTouchSafari()) {
      input.contentEditable = 'true';
      input.readOnly = false;
      try {
        input.focus({ preventScroll: true });
      } catch {
        input.focus();
      }
      if (selection && typeof document.createRange === 'function') {
        const range = document.createRange();
        range.selectNodeContents(input);
        selection.removeAllRanges();
        selection.addRange(range);
      }
      input.setSelectionRange(0, text.length);
    } else {
      try {
        input.focus({ preventScroll: true });
      } catch {
        input.focus();
      }
      input.select();
      input.setSelectionRange(0, text.length);
    }
    return document.execCommand('copy');
  } catch {
    return false;
  } finally {
    input.remove();
    if (selection) {
      selection.removeAllRanges();
      if (savedRange) {
        try {
          selection.addRange(savedRange);
        } catch {
          /* Ignore detached range */
        }
      }
    }
    try {
      active?.focus?.({ preventScroll: true });
    } catch {
      active?.focus?.();
    }
    for (const snapshot of scrollSnapshots) {
      if (snapshot.el.scrollTop !== snapshot.top) {
        snapshot.el.scrollTop = snapshot.top;
      }
      if (snapshot.el.scrollLeft !== snapshot.left) {
        snapshot.el.scrollLeft = snapshot.left;
      }
    }
    if (
      typeof window !== 'undefined' &&
      typeof window.scrollTo === 'function' &&
      (window.scrollX !== savedWindowX || window.scrollY !== savedWindowY)
    ) {
      window.scrollTo(savedWindowX, savedWindowY);
    }
  }
}

export async function copyText(text: string): Promise<void> {
  if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return;
    } catch {
      // Fall through to execCommand when Clipboard API rejects (e.g. transient focus or permission policy).
    }
  }
  if (!execCommandCopy(text)) {
    throw new Error('Clipboard unavailable');
  }
}
