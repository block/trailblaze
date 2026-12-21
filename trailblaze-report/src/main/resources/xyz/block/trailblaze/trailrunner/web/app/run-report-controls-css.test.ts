import { expect, test } from 'bun:test';
import { Window } from 'happy-dom';
import { RUN_REPORT_CSS } from './run-report-css';

test.each([0, 1])('standalone button and link targets adapt to %s touch points', async (maxTouchPoints) => {
  const browser = new Window({ settings: { navigator: { maxTouchPoints } } });
  try {
    const style = browser.document.createElement('style');
    style.textContent = RUN_REPORT_CSS;
    browser.document.head.append(style);
    browser.document.body.innerHTML = '<div class="storyshell"><button class="btn">Inspect</button><a class="btn" href="#">Open</a><details class="storyevidencemenu" open><summary><span class="storyevidencemenulabel">Slot A</span></summary><div class="storyevidencemenulist" role="listbox"><button type="button" class="storyevidencemenuoption" role="option" aria-selected="true"><span class="storyevidencemenuoptionlabel">Slot A</span></button></div></details></div>';
    expect(browser.matchMedia('(pointer: coarse)').matches).toBe(maxTouchPoints > 0);
    for (const control of browser.document.querySelectorAll('.btn')) {
      const css = browser.getComputedStyle(control);
      expect(css.minHeight).toBe(maxTouchPoints > 0 ? '44px' : '34px');
      // Happy DOM cannot expand the button's font: inherit reset. Check link typography
      // here; standalone button typography (14px/400) requires real-browser validation.
      if (control.tagName === 'A') {
        expect(css.fontSize).toBe('12.5px');
        expect(css.fontWeight).toBe('500');
      }
    }
    for (const menuControl of browser.document.querySelectorAll('.storyevidencemenu > summary, .storyevidencemenuoption')) {
      const css = browser.getComputedStyle(menuControl);
      expect(css.minHeight).toBe(maxTouchPoints > 0 ? '44px' : '30px');
    }
  } finally { await browser.happyDOM.abort(); }
});
