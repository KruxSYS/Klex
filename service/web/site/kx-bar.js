// Header bar script, on every site page and the web player (with kx-bar.css).
// The current page's link already has aria-current="page" (the site's header include gets it from nginx
// SSI, ?page=; the player's is in its markup). This script:
//  - on a narrow screen, where the nav is a sideways-scrolling strip, scrolls that link into view;
//  - on the landing page, marks the link (Features, Watch parties, Install) of the section being read,
//    as aria-current="location".
(() => {
  const nav = document.querySelector(".bar nav");
  function reveal(a) {
    if (!nav || !a || nav.scrollWidth <= nav.clientWidth) return;
    const n = nav.getBoundingClientRect(), r = a.getBoundingClientRect();
    if (r.left < n.left || r.right > n.right) nav.scrollLeft += r.left - n.left - (n.width - r.width) / 2;
  }
  reveal(document.querySelector('.bar nav a[aria-current="page"]'));

  const links = [...document.querySelectorAll('.bar nav a[href^="/#"]')];
  const pairs = links
    .map((a) => ({ a, section: document.getElementById(a.getAttribute("href").slice(2)) }))
    .filter((p) => p.section);
  if (!pairs.length) return;
  const bar = document.querySelector(".bar");
  let queued = false;

  function update() {
    queued = false;
    // The reading line: just under the sticky bar, a third of the way down what's left of the screen.
    const top = bar ? bar.getBoundingClientRect().bottom : 0;
    const line = top + (window.innerHeight - top) / 3;
    let current = null;
    for (const p of pairs) {
      const r = p.section.getBoundingClientRect();
      if (r.top <= line && r.bottom > line) current = p;
    }
    for (const p of pairs) {
      if (p === current) {
        if (!p.a.hasAttribute("aria-current")) { p.a.setAttribute("aria-current", "location"); reveal(p.a); }
      } else p.a.removeAttribute("aria-current");
    }
  }
  function queue() {
    if (!queued) { queued = true; requestAnimationFrame(update); }
  }
  window.addEventListener("scroll", queue, { passive: true });
  window.addEventListener("resize", queue);
  window.addEventListener("hashchange", queue);
  update();
})();
