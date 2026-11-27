// The web player's screens: sign in → choose server → host or join → watch.
//
// One screen is shown at a time, under the step bar. The player (video, controls, settings) is
// only in the page on "watch": going there mounts it (dom.js mountStage), leaving unmounts it, so
// nothing can play, or be focused, before a room is hosted or joined. Which transitions are allowed
// is decided in main.js; this module only shows screens and keeps the step bar honest.

import { el, show, setText, mountStage, unmountStage } from "./dom.js?v=__ASSET_V__";

/** screen -> [node, step number] */
const SCREENS = {
  signin: [el.scrSignin, 1],
  server: [el.scrServer, 2],
  choice: [el.scrChoice, 3],
  join: [el.scrJoin, 3],
  host: [el.scrHost, 3],
  channels: [el.scrChannels, 3],
  watch: [el.scrWatch, 4],
};

const STEP_BUTTONS = [el.stepSignin, el.stepServer, el.stepChoice, el.stepWatch];

export const flow = {
  screen: null,
  /** Called with a step number when an earlier step in the bar is clicked. */
  onStep: () => {},
};

export function currentScreen() {
  return flow.screen;
}

/** Show `name` (one of SCREENS). Mounts the player for "watch" and unmounts it for anything else. */
export function go(name) {
  if (!SCREENS[name]) throw new Error(`unknown screen ${name}`);
  const prev = flow.screen;
  flow.screen = name;
  if (name === "watch") mountStage();
  else unmountStage();
  for (const [key, [node]] of Object.entries(SCREENS)) show(node, key === name);
  renderSteps();
  if (prev !== name) {
    // Move focus to the new screen's heading, so keyboard and screen-reader users land on it.
    const heading = SCREENS[name][0]?.querySelector("h1, [data-focus]");
    if (heading) {
      heading.setAttribute("tabindex", "-1");
      heading.focus({ preventScroll: true });
    }
    window.scrollTo({ top: 0 });
  }
  document.body.dataset.screen = name;
}

/** The step bar: done steps are links back (except while watching: "Leave room" is the way out). */
export function renderSteps(serverName) {
  const step = flow.screen ? SCREENS[flow.screen][1] : 1;
  const watching = flow.screen === "watch";
  STEP_BUTTONS.forEach((btn, i) => {
    if (!btn) return;
    const n = i + 1;
    btn.dataset.state = n < step ? "done" : n === step ? "current" : "todo";
    if (n === step) btn.setAttribute("aria-current", "step");
    else btn.removeAttribute("aria-current");
    // Step 1 is never a link once signed in (sign out is in the bar above).
    btn.disabled = !(n < step && n > 1 && !watching);
  });
  if (serverName !== undefined) setText(el.stepServerLabel, serverName ? `Server · ${serverName}` : "Server");
}

export function initFlow() {
  STEP_BUTTONS.forEach((btn, i) => btn?.addEventListener("click", () => flow.onStep(i + 1)));
  for (const b of document.querySelectorAll("[data-back]")) {
    b.addEventListener("click", () => flow.onStep(3, b.dataset.back));
  }
}
