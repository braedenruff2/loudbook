// Reading mode (no voice) keeps his place: LB.topSpot() says which paragraph is at the top of the screen and, in one cut
// by the top edge, how many letters come before the top line; the app (MainActivity.topOfScreen) takes the sentence that
// holds that letter. Back from reading mode, LB.highlight(..., top = true) lights that sentence at the top of the screen;
// LB.place() opens a chapter there without marking it. Real Chromium (layout is needed): node test/sites/topspot.js
const fs = require('fs'), path = require('path');
const { chromium } = require('playwright');
const root = path.join(__dirname, '..', '..');
const bundle = fs.readFileSync(path.join(root, 'app', 'assets', 'web', 'loudbook.js'), 'utf8');
const words = ['river', 'lantern', 'stone', 'quiet', 'morning', 'garden', 'window', 'shadow', 'letter', 'orchard'];
let seed = 7; const rnd = () => (seed = (seed * 1103515245 + 12345) % 2147483648) / 2147483648;
const sentence = (k) => { const n = 8 + Math.floor(rnd() * 10); const w = []; for (let i = 0; i < n; i++) w.push(words[Math.floor(rnd() * words.length)]); w[0] = w[0][0].toUpperCase() + w[0].slice(1); return w.join(' ') + ' ' + k + '.'; };
let k = 0; const paras = [];
for (let p = 0; p < 30; p++) { const s = []; for (let i = 0; i < 3 + (p % 5); i++) s.push(sentence(++k)); paras.push(s.join(' ')); }
const html = `<!doctype html><html><head><meta charset="utf-8"><title>Chapter 3: The Orchard - My Story</title>
<style>body{font:18px/1.5 serif;margin:0 16px}</style></head><body><article><h1>Chapter 3: The Orchard</h1>
${paras.map((t) => '<p>' + t + '</p>').join('\n')}</article></body></html>`;
// Chapter.java's side, as the app does it: the paragraph's first sentence, then on while the next one starts at or before n
const squash = (t) => t.replace(/[\s\u200b-\u200d\ufeff]+/g, '');
function offsetInBlock(ch, i) { let n = 0; for (let j = i - 1; j >= 0 && ch[j].block === ch[i].block; j--) n += [...squash(ch[j].text)].length; return n; }
function sentenceAt(ch, spot) {
  let i = ch.findIndex((c, j) => c.block === spot.i && (j === 0 || ch[j - 1].block !== c.block));
  if (i < 0) return -1;
  while (i + 1 < ch.length && ch[i + 1].block === ch[i].block && offsetInBlock(ch, i + 1) <= spot.n) i++;
  return i;
}
(async () => {
  let bad = 0;
  const check = (name, ok, info) => { console.log((ok ? 'ok   ' : 'FAIL ') + name + (ok || info === undefined ? '' : '  ' + JSON.stringify(info))); if (!ok) bad++; };
  const b = await chromium.launch();
  const pg = await (await b.newContext({ viewport: { width: 412, height: 800 } })).newPage();
  await pg.route('https://example.com/**', (r) => r.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html }));
  await pg.goto('https://example.com/story/chapter-3');
  await pg.evaluate(() => { window.__out = null; window.LoudbookNative = { onChapter: (j) => { window.__out = JSON.parse(j); }, onNoChapter: (j) => { window.__out = { none: JSON.parse(j) }; } }; });
  await pg.addScriptTag({ content: bundle });
  await pg.evaluate(() => LB.run('', true));
  await pg.waitForFunction(() => window.__out);
  const out = await pg.evaluate(() => window.__out);
  check('the page is a chapter', out && out.chunks && out.chunks.length > 50, out && Object.keys(out));
  const ch = out.chunks;
  // where the sentence at index i is on the screen now (mark it, measure, unmark)
  // (a piece the app reads can be several short sentences: the mark starts on its first; measured without letting the
  //  page scroll to it)
  const rectOf = (i) => pg.evaluate(([c, off, i]) => {
    const sb = window.scrollBy, si = Element.prototype.scrollIntoView; window.scrollBy = () => {}; Element.prototype.scrollIntoView = function () {};
    try { LB.highlight(c.block, c.text, off, i); const h = CSS.highlights.get('loudbook-sentence');
      const r = h ? [...h][0].getBoundingClientRect() : null; LB.clear(); return r && { top: r.top, bottom: r.bottom }; }
    finally { window.scrollBy = sb; Element.prototype.scrollIntoView = si; }
  }, [ch[i], offsetInBlock(ch, i), i]);
  // top of the page: the first paragraph (the title), from its start
  let spot = JSON.parse(await pg.evaluate(() => LB.topSpot()));
  check('top of the page: first paragraph, from its start', spot.i === ch[0].block && spot.n === 0, spot);
  // scroll to many places, the top edge cutting paragraphs anywhere: the sentence chosen is the one on the top line
  let tried = 0, fine = 0, misses = [];
  for (let y = 300; y < 6000; y += 137) {
    await pg.evaluate((y) => scrollTo(0, y), y);
    spot = JSON.parse(await pg.evaluate(() => LB.topSpot()));
    if (spot.i < 0) break;
    const i = sentenceAt(ch, spot);
    if (i < 0) { misses.push({ y, spot }); continue; }
    tried++;
    // (the piece starts at the top line or above it, and the next piece in that paragraph starts after it: the piece
    //  holds the top line; a line is 27 px)
    const r = await rectOf(i), next = i + 1 < ch.length && ch[i + 1].block === ch[i].block ? await rectOf(i + 1) : null;
    if (r && r.top <= 12 + 27 && (!next || next.top > 12 - 27)) fine++; else misses.push({ y, spot, i, r, next });
  }
  check('scrolled anywhere: the sentence picked is the one at the top of the screen (' + fine + '/' + tried + ')', tried > 20 && fine === tried && !misses.length, misses.slice(0, 3));
  // a paragraph starting just below the top edge: from its start
  const pTop = await pg.evaluate(() => { const p = document.querySelectorAll('article p')[12]; scrollTo(0, scrollY + p.getBoundingClientRect().top - 3); return p.textContent.slice(0, 20); });
  spot = JSON.parse(await pg.evaluate(() => LB.topSpot()));
  check('a paragraph starting at the top: its first sentence', spot.n === 0 && spot.text.startsWith(pTop.slice(0, 10)), { spot, pTop });
  // back from reading mode: the sentence lit, at the top of the screen
  await pg.evaluate(() => scrollTo(0, 2500));
  spot = JSON.parse(await pg.evaluate(() => LB.topSpot()));
  let i = sentenceAt(ch, spot);
  await pg.evaluate(() => scrollTo(0, 0));       // (the page moved meanwhile: the bars came back, the text size changed)
  const lit = await pg.evaluate(([c, off, i]) => { const m = LB.highlight(c.block, c.text, off, i, true); const h = CSS.highlights.get('loudbook-sentence'); const r = h && [...h][0].getBoundingClientRect(); return { m, text: h && [...h][0].toString().replace(/\s+/g, ' ').trim(), top: r && r.top }; }, [ch[i], offsetInBlock(ch, i), i]);
  check('back from reading mode: that piece is lit (its first sentence)', lit.m && ch[i].text.trim().startsWith(lit.text), lit);
  check('... at the top of the screen', lit.top >= 0 && lit.top <= 16, lit.top);
  await pg.evaluate(() => LB.clear());
  // reading mode opening a chapter at his place: scrolled there, nothing lit
  await pg.evaluate(() => scrollTo(0, 0));
  i = Math.floor(ch.length / 2) + 1;          // (mid-chapter: near the end the page can't scroll that far)
  const placed = await pg.evaluate(([c, off]) => { const m = LB.place(c.block, c.text, off); return { m, marks: CSS.highlights.size, at: LB.at() }; }, [ch[i], offsetInBlock(ch, i)]);
  const r = await rectOf(i);
  check('place(): no mark left on the page', placed.m && placed.marks === 0 && placed.at === -1, placed);
  check('place(): the sentence is at the top of the screen', r && r.top >= 0 && r.top <= 16, r);
  spot = JSON.parse(await pg.evaluate(() => LB.topSpot()));
  // (the top line can end the sentence before it: the app then keeps the place it opened at until he scrolls himself)
  const j2 = sentenceAt(ch, spot), prev = await rectOf(i - 1);
  check('place() then topSpot(): that sentence, or the one before when its end shares the top line', j2 === i || (j2 === i - 1 && prev.bottom > 8), { j2, i, prev });
  await b.close();
  console.log(bad ? bad + ' FAILED' : 'topspot: all passed');
  process.exitCode = bad ? 1 : 0;
})().catch((e) => { console.error(e); process.exit(1); });
