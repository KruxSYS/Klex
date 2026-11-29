# README screenshots of the web player (docs only)

`../readme-shots.mjs` takes `docs/screenshots/web-*.png` against the mock stack. Everything in them is made up: the
accounts are the mock's (`alice` hosts, `carol` joins), "Living room TV" is a scripted WebSocket client that speaks
the app's protocol, and the library is invented titles with generated artwork. No real server, account or title
appears.

```bash
docker compose -f compose.yaml -f service/test/compose.mock.yaml up -d --build
service/test/readme-shots/make-hls.sh /work/projects/androidplexplayer/analysis/readme-shots/hls   # ~1.5 GB, once
NODE_PATH=$(npm root -g)/@playwright/mcp/node_modules \
  node service/test/readme-shots.mjs http://dind:8899 <hls dir> <out dir>
pngquant --quality 75-95 --speed 1 <out dir>/web-*.png   # then copy the ones the README uses
docker compose -f compose.yaml -f service/test/compose.mock.yaml down -v
```

The script deletes and recreates the four channels, and moves their start times back (with `sync` stopped) so they
are mid-programme.

## Artwork (`art/`)

Generated with SwarmUI, model `z-image-turbo-fp8-e4m3fn_flux`, posters 640×960 (saved at 400×600), stills 1280×720,
negative prompt `text, letters, title, typography, watermark` (+ `signs` for the cartoon ones). The two `still-*`
images are also the "video" (`make-hls.sh`).

| File | Prompt |
|---|---|
| northern-lights | cinematic movie poster artwork, no text, no letters, a lone wooden cabin with warm lit windows under vivid green aurora borealis, snowy pine forest, starry night, painterly, moody |
| the-long-harbour | vertical cinematic film still, misty fishing harbour at dusk, small lighthouse, moored boats, a woman in a raincoat standing on the pier seen from behind, muted blue tones, fog |
| quiet-signal | cinematic movie poster artwork, no text, no letters, a giant radio telescope dish in a desert at night sending a thin beam of light into the stars, science fiction thriller, deep blue and teal |
| copper-valley | cinematic movie poster artwork, no text, no letters, a lone rider on horseback in a red rock canyon at sunset, dust in the air, western film, warm copper and orange tones |
| glass-orchard | vertical cinematic film still, a Victorian glass greenhouse full of lemon trees, warm golden afternoon light, a woman reading on a bench, period drama |
| midnight-ferry | vertical cinematic film still, film noir, a small passenger ferry crossing dark water at midnight, city lights reflected, rain, a man in a trench coat at the railing, teal and amber |
| paper-kites | vertical cinematic film still, two children flying colourful paper kites on a green grassy hill, bright blue sky with white clouds, joyful family film |
| last-light-at-vega | vertical cinematic film still, space science fiction, a lone astronaut silhouette standing on a rocky moon before a gigantic glowing blue star, epic scale |
| the-salt-road | vertical cinematic film still, a camel caravan crossing vast white salt flats under a pale sky, heat haze, adventure epic |
| hollow-pines | vertical cinematic film still, horror, a dark dense pine forest at night, a single glowing lantern hanging from a branch, fog between the trees, cold green tint |
| summer-of-tides | vertical cinematic film still, coming of age summer film, teenagers carrying surfboards along a beach at golden hour, long shadows, warm film grain |
| iron-sparrow | vertical cinematic film still, action adventure, a small vintage silver propeller plane flying low between snowy mountain peaks, dramatic clouds, sunlight |
| the-cartographers | vertical cinematic still, period drama series, an old cartographer's desk covered with hand-drawn maps, brass compass and quill, candlelight, a man leaning over the maps |
| starling-bay | vertical illustration, colourful animated children's series key art, a cheerful cartoon seaside town with pastel houses, a lighthouse and a flock of starlings in the sky, a small fox and a seagull on the harbour wall, 3D animation style |
| small-hours | vertical cinematic still, comedy series, a retro all-night diner interior at 3am with pink and blue neon light, a waitress and two regulars laughing at the counter |
| still-northern-lights | wide cinematic film still, 2.39 anamorphic look, a lone wooden cabin with warm lit windows in a snowy clearing under vivid green aurora borealis, a person in a parka standing in the snow looking up, pine forest, starry night |
| still-starling-bay | wide frame from a colourful 3D animated children's series, a cheerful cartoon seaside town with pastel houses and a lighthouse, a small orange fox and a seagull walking along the harbour wall, sunny day, flock of starlings |
