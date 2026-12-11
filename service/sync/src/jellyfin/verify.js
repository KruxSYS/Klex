"use strict";

/**
 * Jellyfin access verification: the MediaBrowser verifier (../mediabrowser/verify.js, shared with Emby)
 * with the Jellyfin dialect. Kept as its own module so the Jellyfin tests and imports stay unchanged.
 */
module.exports = require("../mediabrowser/verify");
