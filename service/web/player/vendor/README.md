# Third-party libraries of the web player

Served from here, not from a CDN, so opening the player tells nobody but klex.kruxsys.com and your own
servers, and the page's Content-Security-Policy can allow scripts from this site only.

| File | From npm | Licence |
|---|---|---|
| `dash.all-4.7.4.min.js` | `dashjs@4.7.4`, `dist/dash.all.min.js` | BSD-3-Clause (`dash.LICENSE.md`) |
| `hls-1.7.3.min.js` | `hls.js@1.7.3`, `dist/hls.min.js` | Apache-2.0 (`hls.LICENSE`) |

Unmodified. To update: `npm pack <name>@<version>`, copy the file under its new version, and put its
`openssl dgst -sha384 -binary <file> | base64` into the `integrity` attribute in `../player.html`.
