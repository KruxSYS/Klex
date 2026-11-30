// The Schedule tab's row text (service/web/player/js/schedule-format.js):  node --test service/test/schedule-format.test.mjs
import test from "node:test";
import assert from "node:assert";
import { rowTitles, minutes } from "../web/player/js/schedule-format.js";

test("an episode reads 'Show' over 'S01E02 · Title'", () => {
  const ep = { type: "episode", grandparentTitle: "Starling Bay", parentIndex: 1, index: 2, title: "A Hat for Fox" };
  assert.deepEqual(rowTitles(ep), { title: "Starling Bay", sub: "S01E02 · A Hat for Fox" });
  assert.equal(rowTitles({ ...ep, parentIndex: 12, index: 103 }).sub, "S12E103 · A Hat for Fox");
  assert.equal(rowTitles({ ...ep, parentIndex: null }).sub, "E02 · A Hat for Fox", "no season number: E02 only");
  assert.equal(rowTitles({ ...ep, parentIndex: null, index: null }).sub, "A Hat for Fox", "no numbers: no code");
});

test("a movie reads its title over its year", () => {
  assert.deepEqual(rowTitles({ type: "movie", title: "Second Feature", year: 2026 }), { title: "Second Feature", sub: "2026" });
  assert.deepEqual(rowTitles({ type: "movie", title: "Untimed" }), { title: "Untimed", sub: "" });
  // An episode without its show falls back to the movie form.
  assert.equal(rowTitles({ type: "episode", title: "Orphan", year: 2020 }).title, "Orphan");
});

test("durations", () => {
  assert.equal(minutes(45 * 60000), "45 min");
  assert.equal(minutes(65 * 60000), "1 h 05 min");
  assert.equal(minutes(-1), "0 min");
});
