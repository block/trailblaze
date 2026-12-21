// Stage state is a projection of existing event occurrences, never a second clock or media feed.
import { ATTACHMENT_MIME, isSafeSessionRelativePath } from '../../../report/run-report-events';
import { theaterStageAdmission } from './run-report-theater-model';
import type { ReportTabHost } from './run-report-tab-host';

export interface StageItem extends StageOccurrence { id: string; source: string; order: number }
export interface StageSlot { key: string; slot: string; latest: StageItem; active: StageItem | null; history: StageHistory }
export interface StageChoice { at?: number; slot?: string; items?: Record<string, string> }

interface OccurrenceIndex { items: StageItem[]; positions: Map<string, number> }

/** A snapshot exposes only its fixed prefix of the shared, once-built occurrence index. */
export class StageHistory implements Iterable<StageItem> {
  readonly #index: OccurrenceIndex;
  constructor(index: OccurrenceIndex, readonly length: number) { this.#index = index; }
  at(position: number): StageItem | undefined {
    return Number.isInteger(position) && position >= 0 && position < this.length ? this.#index.items[position] : undefined;
  }
  indexOf(id: string): number {
    const position = this.#index.positions.get(id);
    return position != null && position < this.length ? position : -1;
  }
  get(id: string): StageItem | undefined { return this.at(this.indexOf(id)); }
  *[Symbol.iterator](): Iterator<StageItem> {
    for (let i = 0; i < this.length; i++) yield this.#index.items[i];
  }
}

const slotKey = (item: StageItem) => JSON.stringify([item.source, item.slot]);

/** Stable occurrence order, including ties. Bytes and paths are not occurrence identities. */
export function stageItems(streams: EventStream[] | null, admits: (t: number) => boolean = Number.isFinite): StageItem[] {
  return (streams || []).flatMap((stream) => (stream.stage || [])
    .filter((mark) => admits(mark.t))
    .map((mark) => ({ ...mark, source: stream.name, id: JSON.stringify([stream.name, mark.index]), order: 0 })))
    .sort((a, b) => a.t - b.t).map((item, order) => ({ ...item, order }));
}

// Copy only slots touched by this advance, once per batch. Previously returned projections keep
// their own latest/active/history, including when a preview rewinds and playback advances again.
function advanceStage(slots: Map<string, StageSlot>, items: StageItem[], indexes: Map<string, OccurrenceIndex>, from: number, to: number): void {
  const touched = new Set<string>();
  for (let i = from; i < to; i++) {
    const item = items[i], key = slotKey(item);
    let slot = slots.get(key);
    if (!touched.has(key)) {
      slot = slot ? { ...slot } : { key, slot: item.slot, latest: item, active: null, history: new StageHistory(indexes.get(key)!, 0) };
      slots.set(key, slot); touched.add(key);
    }
    slot!.latest = item;
    slot!.active = item.attachment ? item : null;
    if (item.attachment) slot!.history = new StageHistory(indexes.get(key)!, slot!.history.length + 1);
  }
}

/** Inclusive ordered prefix; a clear changes only its slot and never deletes observed history. */
export function stageAt(items: StageItem[], epochMs: number): StageSlot[] {
  return stageProjection(items)(epochMs);
}

/** Advance only new occurrences; rewind rebuilds the prefix, and unchanged boundaries reuse it. */
export function stageProjection(items: StageItem[]): (epochMs: number) => StageSlot[] {
  const indexes = new Map<string, OccurrenceIndex>();
  for (const item of items) {
    const key = slotKey(item);
    let index = indexes.get(key);
    if (!index) { index = { items: [], positions: new Map() }; indexes.set(key, index); }
    if (item.attachment) { index.positions.set(item.id, index.items.length); index.items.push(item); }
  }
  let boundary = 0, slots: StageSlot[] = [];
  const state = new Map<string, StageSlot>();
  return (epochMs) => {
    let lo = 0, hi = items.length;
    while (lo < hi) {
      const mid = Math.floor((lo + hi) / 2);
      if (items[mid].t <= epochMs) lo = mid + 1; else hi = mid;
    }
    if (lo !== boundary) {
      if (lo < boundary) { state.clear(); boundary = 0; }
      advanceStage(state, items, indexes, boundary, lo);
      boundary = lo; slots = [...state.values()];
    }
    return slots;
  };
}

/** Preview uses automatic state without destroying a deliberate choice on the committed clock. */
export function stageSelection(slots: StageSlot[], choice: StageChoice, committed: number, previewing: boolean) {
  if (choice.at !== committed) { choice.at = committed; choice.slot = undefined; choice.items = {}; }
  const deliberate = !previewing;
  const slot = (deliberate && slots.find((s) => s.key === choice.slot)) ||
    slots.reduce<StageSlot | undefined>((latest, s) => !latest || s.latest.order > latest.latest.order ? s : latest, undefined);
  const picked = slot && deliberate && choice.items?.[slot.key];
  const item = slot && (picked ? slot.history.get(picked) : slot.active);
  return { slot, item: item || null, inspecting: !!picked, note: picked ? item?.note : slot?.latest.note };
}

/** Only native media with nonempty, session-owned bytes is eligible for inline presentation. */
export function stageMediaKind(ref: AttachmentRef): 'image' | 'audio' | 'video' | null {
  if (ref.sizeBytes <= 0 || !isSafeSessionRelativePath(ref.path) || !ATTACHMENT_MIME.test(ref.mimeType)) return null;
  return ref.mimeType.split('/')[0].toLowerCase() as 'image' | 'audio' | 'video';
}

const CHEVRON_DOWN_ICON = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="m7 10 5 5 5-5"/></svg>';
const CHECK_ICON = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="m5 12.5 4.5 4.5L19 7.5"/></svg>';

/** Mount only when marks exist. The host owns the established session lookup and inspect dialog. */
export function mountStageEvidence(shell: HTMLElement, host: ReportTabHost, choice: StageChoice) {
  const items = stageItems(host.events, theaterStageAdmission({ trace: host.session.trace || [], clips: host.clips }));
  if (!items.length) return { update(_shown: number, _committed: number, _preview: boolean) {}, dispose() {} };
  // Read before inserting evidence nodes; the shell width does not depend on them.
  let wide = shell.clientWidth >= 1152;
  const main = shell.querySelector<HTMLElement>('.storymain')!;
  const panel = document.createElement('aside');
  panel.className = 'storyevidence'; panel.hidden = true;
  panel.setAttribute('aria-label', 'Stage evidence');
  const toggle = document.createElement('button');
  toggle.type = 'button'; toggle.className = 'btn storyevidenceopen'; toggle.hidden = true;
  const dialog = document.createElement('dialog');
  dialog.className = 'storyevidencedialog'; dialog.setAttribute('aria-label', 'Stage evidence');
  const close = document.createElement('button');
  close.type = 'button'; close.className = 'btn'; close.textContent = 'Close';
  const body = document.createElement('div'); body.className = 'storyevidencebody';
  dialog.append(close);
  main.append(panel, toggle, dialog);
  let shown = NaN, committed = NaN, preview = false, key = '';
  let revision = 0, transferringFocus = false, menuEscaped = false;
  const listeners = new AbortController();
  const { signal } = listeners;
  const project = stageProjection(items);
  let slots: StageSlot[] = [];
  let sourcePage = 0, historyPage = 0;
  let selected: ReturnType<typeof stageSelection> = { slot: undefined, item: null, inspecting: false, note: undefined };
  const release = () => {
    revision++;
    body.querySelectorAll('img').forEach((el) => el.removeAttribute('src'));
    body.querySelectorAll<HTMLMediaElement>('audio,video').forEach((el) => { el.pause(); el.removeAttribute('src'); el.load(); });
    body.replaceChildren();
  };
  const restore = () => { if (!toggle.hidden) toggle.focus(); };
  function clearMenuPosition(list: HTMLElement): void {
    list.style.position = '';
    list.style.top = '';
    list.style.bottom = '';
    list.style.left = '';
    list.style.right = '';
    list.style.width = '';
    list.style.maxHeight = '';
  }
  const clippedOutside = (rect: DOMRect, bounds: { top: number; bottom: number; left: number; right: number; width: number; height: number }): boolean =>
    (bounds.height > 0 && (rect.bottom <= bounds.top || rect.top >= bounds.bottom)) ||
    (bounds.width > 0 && (rect.right <= bounds.left || rect.left >= bounds.right));
  function positionMenu(menu: HTMLDetailsElement, summary: HTMLElement, list: HTMLElement, scrollContainer?: Element | null): void {
    const rect = summary.getBoundingClientRect();
    if (!rect.width && !rect.height) {
      clearMenuPosition(list);
      return;
    }
    const viewport = { top: 0, bottom: window.innerHeight, left: 0, right: window.innerWidth, width: window.innerWidth, height: window.innerHeight };
    const host = dialog.open ? dialog : panel;
    if (clippedOutside(rect, viewport) || clippedOutside(rect, host.getBoundingClientRect())) {
      clearMenuPosition(list);
      menu.open = false;
      return;
    }
    if (!dialog.open) {
      if (scrollContainer && scrollContainer !== host && scrollContainer !== document.documentElement && scrollContainer !== document.body && clippedOutside(rect, scrollContainer.getBoundingClientRect())) {
        clearMenuPosition(list);
        menu.open = false;
        return;
      }
      for (let node = host.parentElement; node && node !== document.documentElement && node !== document.body; node = node.parentElement) {
        if (node === scrollContainer) continue;
        const style = window.getComputedStyle?.(node);
        if (!style) continue;
        const clipY = /^(auto|scroll|hidden|clip)$/.test(style.overflowY);
        const clipX = /^(auto|scroll|hidden|clip)$/.test(style.overflowX);
        if (!clipX && !clipY) continue;
        const box = node.getBoundingClientRect();
        if (
          (clipY && box.height > 0 && (rect.bottom <= box.top || rect.top >= box.bottom)) ||
          (clipX && box.width > 0 && (rect.right <= box.left || rect.left >= box.right))
        ) {
          clearMenuPosition(list);
          menu.open = false;
          return;
        }
      }
    }
    const margin = 12;
    const gap = 4;
    const width = Math.min(rect.width, window.innerWidth - margin * 2);
    const left = Math.max(margin, Math.min(rect.left, window.innerWidth - margin - width));
    const below = window.innerHeight - rect.bottom - gap - margin;
    const above = rect.top - gap - margin;
    const openAbove = below < 160 && above > below;
    const space = Math.max(96, openAbove ? above : below);
    list.style.position = 'fixed';
    list.style.left = `${Math.round(left)}px`;
    list.style.right = 'auto';
    list.style.width = `${Math.round(width)}px`;
    list.style.maxHeight = `${Math.round(Math.min(288, space))}px`;
    if (openAbove) {
      list.style.top = 'auto';
      list.style.bottom = `${Math.round(window.innerHeight - rect.top + gap)}px`;
    } else {
      list.style.top = `${Math.round(rect.bottom + gap)}px`;
      list.style.bottom = 'auto';
    }
  }
  const syncOpenMenus = (scrollTarget?: EventTarget | null) => {
    const scrollContainer = scrollTarget instanceof Element ? scrollTarget : null;
    body.querySelectorAll<HTMLDetailsElement>('details.storyevidencemenu[open]').forEach((menu) => {
      if (scrollTarget && scrollTarget !== window && scrollTarget !== document && (!scrollContainer || !scrollContainer.contains(menu))) return;
      const summary = menu.querySelector<HTMLElement>(':scope > summary');
      const list = menu.querySelector<HTMLElement>(':scope > .storyevidencemenulist');
      if (summary && list) positionMenu(menu, summary, list, scrollContainer);
    });
  };
  document.addEventListener('click', (event) => {
    const target = event.target as Node | null;
    body.querySelectorAll<HTMLDetailsElement>('details.storyevidencemenu[open]').forEach((menu) => {
      if (!target || !menu.contains(target)) menu.open = false;
    });
  }, { signal });
  window.addEventListener('resize', () => syncOpenMenus(), { signal });
  window.addEventListener('scroll', (event) => syncOpenMenus(event.target), { signal, capture: true, passive: true });
  close.onclick = () => dialog.close();
  dialog.addEventListener('cancel', (event) => {
    const openMenu = body.querySelector<HTMLDetailsElement>('details.storyevidencemenu[open]');
    if (!openMenu && !menuEscaped) return;
    event.preventDefault();
    if (openMenu) {
      openMenu.open = false;
      openMenu.querySelector('summary')?.focus();
    }
  });
  dialog.addEventListener('close', () => { key = ''; render(); if (!transferringFocus) restore(); transferringFocus = false; });
  toggle.onclick = () => { dialog.showModal(); key = ''; render(); close.focus(); };
  function render(): void {
    if (!Number.isFinite(shown)) return;
    selected = stageSelection(slots, choice, committed, preview);
    const { slot, item, inspecting, note } = selected;
    const visible = slots.some((s) => s.history.length || s.latest.note);
    panel.hidden = !wide || !visible;
    toggle.hidden = wide || !visible;
    main.classList.toggle('storyhasevidence', wide && visible);
    toggle.textContent = item?.openLabel || slot?.latest.openLabel || 'View evidence';
    if (!visible && dialog.open) dialog.close();
    const nextKey = JSON.stringify([wide, dialog.open, slot?.key, item?.id, inspecting]);
    if (key === nextKey) return;
    key = nextKey;
    release();
    if (!visible || (!wide && !dialog.open)) return;
    (wide ? panel : dialog).append(body);
    const heading = document.createElement('h3'); heading.textContent = 'Evidence';
    body.append(heading);
    // Bound live options, not retained evidence. Paging can reach every slot and occurrence.
    const counts = new Map<string, number>();
    for (const s of slots) counts.set(s.slot, (counts.get(s.slot) || 0) + 1);
    pagedMenu('slot', 'Evidence slot', slots.length, (i) => {
      const s = slots[i];
      return { value: s.key, text: counts.get(s.slot)! > 1 ? `${s.slot} · ${s.latest.source}` : s.slot };
    }, slots.indexOf(slot!), sourcePage, (page) => { sourcePage = page; }, (value) => {
      choice.slot = value; historyPage = 0; key = ''; render();
      body.querySelector<HTMLElement>('details[data-stage-menu="slot"] > summary')?.focus();
    });
    if (!slot) return;
    pagedMenu('occurrence', 'Evidence occurrence', slot.history.length + 1, (i) => {
      if (i === 0) return { value: '', text: slot.active ? 'Automatic · latest mark' : 'Automatic · nothing selected' };
      const entry = slot.history.at(i - 1)!;
      return { value: entry.id, text: `${entry.observed ? 'Observation' : 'Mark'} ${i} · ${entry.attachment?.label || entry.source}` };
    }, inspecting && item ? slot.history.indexOf(item.id) + 1 : 0, historyPage, (page) => { historyPage = page; }, (value) => {
      choice.slot = slot.key;
      choice.items = { ...choice.items, [slot.key]: value };
      key = ''; render();
      body.querySelector<HTMLElement>('details[data-stage-menu="occurrence"] > summary')?.focus();
    });
    const status = document.createElement('p');
    status.textContent = inspecting ? 'Inspecting history · not a selection by the event' : item?.observed ? 'Observation' : item ? 'Selected by the event' : 'Nothing selected';
    body.append(status);
    if (note) { const text = document.createElement('p'); text.textContent = note; body.append(text); }
    if (!item?.attachment) return;
    const ref = item.attachment;
    const kind = stageMediaKind(ref);
    const src = kind ? host.attachmentSrc?.(ref) : null;
    if (kind && src) {
      const media = document.createElement(kind === 'image' ? 'img' : kind);
      if (media instanceof HTMLImageElement) media.alt = ref.label || 'Original attachment';
      else { media.controls = true; media.preload = 'none'; }
      media.src = src;
      const mounted = revision;
      media.addEventListener('error', () => {
        if (mounted !== revision) return;
        media.removeAttribute('src'); media.remove();
        const note = document.createElement('p'); note.textContent = 'Original media unavailable'; body.append(note);
      }, { once: true });
      body.append(media);
    } else {
      const note = document.createElement('p'); note.textContent = 'Original media unavailable'; body.append(note);
    }
    if (host.openAttachment) {
      const open = document.createElement('button'); open.type = 'button'; open.className = 'btn';
      open.textContent = item.openLabel || 'Inspect original';
      open.onclick = () => {
        body.querySelectorAll<HTMLMediaElement>('audio,video').forEach((media) => media.pause());
        // The generic dialog is outside this native dialog's top layer.
        if (dialog.open) { transferringFocus = true; dialog.close(); }
        host.openAttachment!(ref, wide ? open : toggle);
      };
      body.append(open);
    }
  }
  function pagedMenu(
    kind: 'slot' | 'occurrence',
    label: string,
    length: number,
    entryAt: (i: number) => { value: string; text: string },
    selectedIndex: number,
    page: number,
    setPage: (page: number) => void,
    onSelect: (value: string) => void,
  ): HTMLDetailsElement {
    const size = 100, last = Math.floor((length - 1) / size);
    page = Math.max(0, Math.min(last, page));
    const selectedEntry = selectedIndex >= 0 && selectedIndex < length ? entryAt(selectedIndex) : undefined;
    const menu = document.createElement('details');
    menu.className = 'storyevidencemenu';
    menu.dataset.stageMenu = kind;
    const summary = document.createElement('summary');
    const summaryText = selectedEntry?.text ?? '';
    summary.setAttribute('aria-label', summaryText ? `${label}: ${summaryText}` : label);
    if (summaryText) summary.title = summaryText;
    const summaryLabel = document.createElement('span');
    summaryLabel.className = 'storyevidencemenulabel';
    summaryLabel.textContent = summaryText;
    const chevron = document.createElement('span');
    chevron.className = 'storyevidencemenuchev';
    chevron.setAttribute('aria-hidden', 'true');
    chevron.innerHTML = CHEVRON_DOWN_ICON;
    summary.append(summaryLabel, chevron);
    const list = document.createElement('div');
    list.className = 'storyevidencemenulist';
    list.tabIndex = -1;
    list.setAttribute('role', 'listbox');
    list.setAttribute('aria-label', label);
    menu.append(summary, list);
    const buttons: Array<{ button: HTMLButtonElement; delta: number }> = [];
    const openMenu = () => {
      for (const other of body.querySelectorAll<HTMLDetailsElement>('details.storyevidencemenu[open]')) {
        if (other !== menu) other.open = false;
      }
      menu.open = true;
      positionMenu(menu, summary, list);
      const focusTarget = list.querySelector<HTMLElement>('[aria-selected="true"]') ?? list.querySelector<HTMLElement>('.storyevidencemenuoption');
      focusTarget?.focus({ preventScroll: true });
      focusTarget?.scrollIntoView?.({ block: 'nearest' });
    };
    menu.addEventListener('toggle', () => {
      if (!menu.open) return;
      for (const other of body.querySelectorAll<HTMLDetailsElement>('details.storyevidencemenu[open]')) {
        if (other !== menu) other.open = false;
      }
      positionMenu(menu, summary, list);
      if (!list.contains(document.activeElement)) {
        const focusTarget = list.querySelector<HTMLElement>('[aria-selected="true"]') ?? list.querySelector<HTMLElement>('.storyevidencemenuoption');
        focusTarget?.focus({ preventScroll: true });
        focusTarget?.scrollIntoView?.({ block: 'nearest' });
      }
    });
    list.addEventListener('click', (event) => {
      const option = (event.target as Element | null)?.closest<HTMLButtonElement>('.storyevidencemenuoption');
      if (!option) return;
      const value = option.dataset.value ?? '';
      menu.open = false;
      if (value === selectedEntry?.value) { summary.focus(); return; }
      onSelect(value);
    });
    menu.addEventListener('keydown', (event) => {
      if (event.key === 'Escape' && menu.open) {
        event.preventDefault();
        event.stopPropagation();
        menuEscaped = true;
        queueMicrotask(() => { menuEscaped = false; });
        menu.open = false;
        summary.focus();
        return;
      }
      const step = event.key === 'ArrowDown' ? 1 : event.key === 'ArrowUp' ? -1 : 0;
      if (step) {
        event.preventDefault();
        event.stopPropagation();
        if (!menu.open) { openMenu(); return; }
        const options = [...list.querySelectorAll<HTMLButtonElement>('.storyevidencemenuoption')];
        if (!options.length) return;
        const index = options.indexOf(document.activeElement as HTMLButtonElement);
        const next = options[index < 0 ? (step > 0 ? 0 : options.length - 1) : (index + step + options.length) % options.length];
        next?.focus({ preventScroll: true });
        next?.scrollIntoView?.({ block: 'nearest' });
        return;
      }
      if ((event.key === 'Home' || event.key === 'End') && menu.open) {
        event.preventDefault();
        event.stopPropagation();
        const options = [...list.querySelectorAll<HTMLButtonElement>('.storyevidencemenuoption')];
        const next = event.key === 'Home' ? options[0] : options[options.length - 1];
        next?.focus({ preventScroll: true });
        next?.scrollIntoView?.({ block: 'nearest' });
      }
    });
    menu.addEventListener('focusout', (event) => {
      const next = event.relatedTarget as Node | null;
      if (next && !menu.contains(next)) menu.open = false;
    });
    function showPage() {
      const start = page * size, end = Math.min(length, start + size);
      const options: HTMLButtonElement[] = [];
      const append = (i: number) => {
        const entry = entryAt(i);
        const option = document.createElement('button');
        option.type = 'button';
        option.tabIndex = -1;
        option.className = 'storyevidencemenuoption';
        option.setAttribute('role', 'option');
        option.setAttribute('aria-selected', String(i === selectedIndex));
        option.dataset.value = entry.value;
        option.title = entry.text;
        const text = document.createElement('span');
        text.className = 'storyevidencemenuoptionlabel';
        text.textContent = entry.text;
        const check = document.createElement('span');
        check.className = 'storyevidencemenucheck';
        check.setAttribute('aria-hidden', 'true');
        check.innerHTML = CHECK_ICON;
        option.append(text, check);
        options.push(option);
      };
      if (selectedIndex >= 0 && (selectedIndex < start || selectedIndex >= end)) append(selectedIndex);
      for (let i = start; i < end; i++) append(i);
      list.replaceChildren(...options);
      for (const { button, delta } of buttons) button.disabled = delta < 0 ? page === 0 : page === last;
    }
    body.append(menu);
    if (last > 0) {
      const pager = document.createElement('div');
      pager.className = 'storyevidencepager';
      for (const delta of [-1, 1]) {
        const button = document.createElement('button'); button.type = 'button'; button.className = 'btn';
        button.textContent = `${delta < 0 ? 'Previous' : 'Next'} ${label.toLowerCase()} page`;
        // Paging only changes this menu, not the selected media or the report clock.
        button.onclick = () => { page += delta; setPage(page); showPage(); summary.focus(); };
        buttons.push({ button, delta }); pager.append(button);
      }
      body.append(pager);
    }
    showPage();
    return menu;
  }
  const measure = () => {
    const next = shell.clientWidth >= 1152;
    if (next === wide) return;
    wide = next;
    if (wide && dialog.open) dialog.close();
    key = ''; render();
  };
  const observer = new ResizeObserver(measure); observer.observe(shell);
  return {
    update(at: number, atCommitted: number, previewing: boolean) {
      if (shown === at && committed === atCommitted && preview === previewing) return;
      const wasPreview = preview;
      shown = at; committed = atCommitted; preview = previewing;
      const next = project(shown);
      const reset = choice.at !== committed && (!!choice.slot || Object.values(choice.items || {}).some(Boolean));
      if (next === slots && !reset && selected.inspecting === false && !wasPreview && !previewing) {
        choice.at = committed; return;
      }
      if (next !== slots) { slots = next; key = ''; }
      render();
    },
    dispose() {
      listeners.abort(); observer.disconnect(); release(); if (dialog.open) dialog.close();
      panel.remove(); toggle.remove(); dialog.remove(); main.classList.remove('storyhasevidence');
    },
  };
}
