# Sentinel-GEM Monitor

React frontend for the Sentinel-GEM story overview.

## Local development

Start the engine, then run:

```powershell
npm install
npm run dev
```

Open `http://localhost:5173`. The Vite server forwards `/api` requests to
`http://localhost:8080` by default. Set `ENGINE_URL` to use another engine:

```powershell
$env:ENGINE_URL = "http://localhost:8081"
npm run dev
```

The world map uses the public OpenFreeMap Liberty style by default. Override it
with any MapLibre-compatible style URL:

```powershell
$env:VITE_MAP_STYLE_URL = "https://example.com/style.json"
npm run dev
```

## UI regression checks

```powershell
npx playwright install chromium
npm run test:ui
```

The browser checks run against a local Vite server with deterministic API data
and a local map style. They cover smartphone/tablet widths of 360, 390 and 768
CSS pixels and desktop widths from 800 to 1600 pixels, long content, filters,
touch and keyboard selection, map controls, details, orientation changes and
error states. Below 800 pixels wide or 600 pixels high (including phone landscape),
the Lagebild stacks its map and events with page scrolling; closing details
restores the previous position.
Failure screenshots are written to `test-results`.

## Production build

```powershell
npm run build
npm run preview
```

The static build is written to `dist`. `npm run preview` uses the same
`ENGINE_URL` proxy. When serving `dist` elsewhere, configure that server to
forward `/api` to the engine.

The initial Lagebild bundle excludes MapLibre and the Explore/Statistics views.
The map has its own loading boundary, so loading its code does not suspend the
story list. Its first load follows the first story response or error; once
enabled, it stays mounted during retries and refreshes, preserving the camera.
Country options load on filter interaction or an existing country
filter. Visible map markers share a four-request thumbnail queue; each cluster's
first preview has priority over its two supplementary images. Offscreen requests
are canceled and unused object URLs are released. Metadata batches update markers
progressively rather than waiting for every batch to finish.
Images in the list, details and map show a distinct loading label until the
browser has loaded them. Missing sources and failed downloads or image decoding
show an unavailable-image label in the same frame; changing the source resets
the state. Map clusters keep the same states on each of their three cards.
If the HTTPS gateway adds a Content Security Policy, its `img-src` must permit
`blob:` for the decoded map previews; their network requests remain same-origin.

The production nginx template negotiates gzip for static text files and API JSON.
HTTP/2 must additionally be enabled at the outer HTTPS proxy; see
[`docs/operations.md`](../docs/operations.md).
