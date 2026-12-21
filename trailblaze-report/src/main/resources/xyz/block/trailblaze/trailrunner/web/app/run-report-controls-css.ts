// Shared control primitives for the full report and scoped tab entries.
export const REPORT_BUTTON_CSS = `
button.btn, a.btn { min-height: 34px; display: inline-flex; align-items: center; justify-content: center; gap: 6px; background: var(--bg3); border: 1px solid var(--line2); color: var(--txt); border-radius: var(--r-sm); padding: 6px 11px; font-size: 12.5px; font-weight: var(--font-weight-emphasis); cursor: pointer; transition: color 120ms ease-out, background-color 120ms ease-out, border-color 120ms ease-out, transform 100ms ease-out; }
button.btn:disabled { opacity: .4; cursor: default; }
/* The all-runs Compare is a real navigation to another document, so it is an anchor rather than
   a button — it must still read as the button standing next to it. */
a.btn { text-decoration: none; }
button.btn:not(:disabled):hover, a.btn:hover { border-color: var(--run); background: var(--button-hover); }
button.btn:not(:disabled):active, a.btn:active { transform: translateY(1px); }
`;

export const REPORT_TOUCH_BUTTON_CSS = `
@media (pointer: coarse) { button.btn, a.btn { min-height: 44px; } }
`;

export const REPORT_CONTROL_FOCUS_CSS = `
button:focus-visible, a.btn:focus-visible, [role="button"]:focus-visible, summary:focus-visible, input:focus-visible, .shot:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; }
`;
