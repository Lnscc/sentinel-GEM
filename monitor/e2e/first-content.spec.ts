import { expect, test } from "@playwright/test";

const firstPage = { stories: [{
  id: "first", effectiveFrom: "2026-12-12T10:00:00Z", effectiveTo: "2026-12-12T11:00:00Z",
  representativeArticle: { title: "Erstes nutzbares Ereignis", domain: "example.org", mainImageUrl: null },
  location: null, memberCount: 1, sourceCount: 1,
}], total: 1 };
const previewImage = `/api/articles/1/thumbnail?v=${"a".repeat(64)}`;
const previewPage = { ...firstPage, stories: firstPage.stories.map((story) => ({
  ...story, mapPreview: { latitude: 20, longitude: 0, imageUrl: previewImage },
})) };

for (const idleCallback of [true, false]) {
  test(`lädt das Kartenmodul vor der Listenantwort und hält Ereignisse unabhängig (${idleCallback ? "Idle" : "Timer"})`, async ({ page }) => {
    if (!idleCallback) await page.addInitScript(() => {
      Object.defineProperty(window, "requestIdleCallback", { value: undefined });
    });
    let releaseStories!: () => void;
    let releaseMap!: () => void;
    const storiesReady = new Promise<void>((resolve) => { releaseStories = resolve; });
    const mapReady = new Promise<void>((resolve) => { releaseMap = resolve; });
    let maps = 0;
    let countries = 0;
    let mapModules = 0;
    let abortedPreloads = 0;
    page.on("requestfailed", (request) => {
      if (new URL(request.url()).pathname === "/src/features/live-map/LiveMap.tsx"
        && request.resourceType() === "fetch") abortedPreloads++;
    });
    const starts: string[] = [];
    page.on("request", (request) => {
      const path = new URL(request.url()).pathname;
      if (path === "/api/stories") starts.push("stories");
      if (path === "/src/features/live-map/LiveMap.tsx") starts.push("module");
    });
    await page.route("**/src/features/live-map/LiveMap.tsx*", async (route) => {
      mapModules++;
      await mapReady;
      if (!route.request().failure()) await route.continue();
    });
    await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => route.fulfill({
      json: { version: 8, sources: {}, layers: [{ id: "background", type: "background", paint: { "background-color": "#dbeae3" } }] },
    }));
    await page.route("**/api/stories**", async (route) => {
      const url = new URL(route.request().url());
      if (url.pathname.endsWith("/countries")) { countries++; return route.fulfill({ json: [] }); }
      if (url.pathname.endsWith("/map-positions")) { maps++; return route.fulfill({ json: [] }); }
      if (url.pathname.endsWith("/map-markers")) return route.fulfill({ json: [] });
      await storiesReady;
      return route.fulfill({ json: firstPage });
    });
    try {
      await page.goto("/", { waitUntil: "domcontentloaded" });
      await expect(page.getByRole("heading", { name: "Priorisierte Ereignisse" })).toBeVisible();
      await expect.poll(() => mapModules).toBe(1);
      expect(starts.indexOf("stories")).toBeGreaterThanOrEqual(0);
      expect(starts.indexOf("module")).toBeGreaterThan(starts.indexOf("stories"));
      expect(maps).toBe(0);
      expect(countries).toBe(0);
      expect(await page.locator("canvas").count()).toBe(0);

      releaseStories();
      await expect.poll(() => abortedPreloads).toBe(1);
      await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
      await expect(page.getByText("Karte wird vorbereitet …")).toBeVisible();
      await expect(page.getByRole("button", { name: "Aktualisieren" })).toBeEnabled();
      expect(countries).toBe(0);
      expect(await page.locator("canvas").count()).toBe(0);

      releaseMap();
      await expect(page.getByLabel("Interaktive Weltkarte der aktuellen Ereignisse")).toBeVisible();
      expect(maps).toBe(1);
      expect(mapModules).toBe(2);
    } finally {
      releaseStories();
      releaseMap();
    }
  });
}

test("initialisiert Worker und Style nach vollständigem Modul-Prefetch während die Liste noch wartet", async ({ page }) => {
  let releaseStories!: () => void;
  const storiesReady = new Promise<void>((resolve) => { releaseStories = resolve; });
  let positions = 0;
  let styles = 0;
  let metadata = 0;
  await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => {
    styles++;
    return route.fulfill({ json: { version: 8, sources: {}, layers: [] } });
  });
  await page.route("**/api/stories**", async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith("/map-positions")) { positions++; return route.fulfill({ json: [] }); }
    if (url.pathname.endsWith("/map-markers")) { metadata++; return route.fulfill({ json: [] }); }
    if (url.pathname.endsWith("/countries")) return route.fulfill({ json: [] });
    await storiesReady;
    return route.fulfill({ json: firstPage });
  });
  try {
    await page.goto("/", { waitUntil: "domcontentloaded" });
    await expect(page.getByLabel("Interaktive Weltkarte der aktuellen Ereignisse")).toBeVisible();
    await expect.poll(() => styles).toBe(1);
    await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toHaveCount(0);
    expect(positions).toBe(0);
    expect(metadata).toBe(0);
    releaseStories();
    await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
    await expect.poll(() => positions).toBe(1);
    expect(styles).toBe(1);
    expect(metadata).toBe(0);
  } finally { releaseStories(); }
});

for (const preview of [true, false]) {
  test(`lädt vollständige Positionen ${preview ? "mit Vorschau erst nach" : "ohne Vorschau unabhängig von"} der Karteninitialisierung`, async ({ page }) => {
    let releaseStyle!: () => void;
    let releasePositions!: () => void;
    const styleReady = new Promise<void>((resolve) => { releaseStyle = resolve; });
    const positionsReady = new Promise<void>((resolve) => { releasePositions = resolve; });
    let styles = 0;
    let positions = 0;
    let metadata = 0;
    await page.route("https://tiles.openfreemap.org/styles/liberty", async (route) => {
      styles++; await styleReady;
      return route.fulfill({ json: { version: 8, sources: {}, layers: [] } });
    });
    await page.route("**/api/articles/*/thumbnail?*", (route) => route.fulfill({ contentType: "image/svg+xml",
      body: '<svg xmlns="http://www.w3.org/2000/svg" width="82" height="50"><rect width="82" height="50" fill="green"/></svg>' }));
    await page.route("**/api/stories**", async (route) => {
      const url = new URL(route.request().url());
      if (url.pathname.endsWith("/map-positions")) { positions++; await positionsReady; return route.fulfill({ json: [] }); }
      if (url.pathname.endsWith("/map-markers")) { metadata++; return route.fulfill({ json: [] }); }
      if (url.pathname.endsWith("/countries")) return route.fulfill({ json: [] });
      return route.fulfill({ json: preview ? previewPage : firstPage });
    });
    try {
      await page.goto("/", { waitUntil: "domcontentloaded" });
      await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
      await expect.poll(() => styles).toBe(1);
      if (preview) expect(positions).toBe(0);
      else await expect.poll(() => positions).toBe(1);
      expect(metadata).toBe(0);
      releaseStyle();
      await expect.poll(() => positions).toBe(1);
      if (preview) {
        await expect(page.getByRole("button", { name: "Ereignis: Erstes nutzbares Ereignis" }).locator("img")).toHaveCSS("opacity", "1");
        expect(metadata).toBe(0);
      }
      releasePositions();
      await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
      expect(positions).toBe(1);
    } finally { releaseStyle(); releasePositions(); }
  });
}

for (const failure of ["style", "WebGL"]) {
test(`schließt das Vorschau-Startup-Gate bei ${failure}-Fehler mit sichtbarem Fehler ab`, async ({ page }) => {
  let positions = 0;
  if (failure === "WebGL") await page.addInitScript(() => {
    const getContext = HTMLCanvasElement.prototype.getContext;
    HTMLCanvasElement.prototype.getContext = function (...args: Parameters<typeof getContext>) {
      if (["webgl", "webgl2", "experimental-webgl"].includes(String(args[0]))) return null;
      return getContext.apply(this, args);
    } as typeof getContext;
  });
  await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => route.fulfill({ status: 500, body: "style unavailable" }));
  await page.route("**/api/stories**", (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith("/map-positions")) { positions++; return route.fulfill({ json: [] }); }
    if (url.pathname !== "/api/stories") return route.fulfill({ json: [] });
    return route.fulfill({ json: previewPage });
  });
  await page.goto("/", { waitUntil: "domcontentloaded" });
  await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
  await expect(page.getByRole("alert")).toContainText("Die Karte konnte nicht vorbereitet werden.");
  if (failure === "WebGL") await expect(page.getByRole("alert")).toContainText(/WebGL/i);
  await expect.poll(() => positions).toBe(1);
  await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Aktualisieren" })).toBeEnabled();
});
}

test("erhält Ereignisse und Navigation auch wenn das Vorladen der Karte fehlschlägt", async ({ page }) => {
  let releaseStories!: () => void;
  const storiesReady = new Promise<void>((resolve) => { releaseStories = resolve; });
  let mapAttempts = 0;
  let positions = 0;
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.route("**/src/features/live-map/LiveMap.tsx*", (route) => { mapAttempts++; return route.abort(); });
  await page.route("**/api/stories**", async (route) => {
    const pathname = new URL(route.request().url()).pathname;
    if (pathname.endsWith("/map-positions")) positions++;
    if (pathname !== "/api/stories") return route.fulfill({ json: [] });
    await storiesReady;
    return route.fulfill({ json: previewPage });
  });
  try {
    await page.goto("/", { waitUntil: "domcontentloaded" });
    await expect.poll(() => mapAttempts).toBeGreaterThan(0);
    releaseStories();
    await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
    await expect(page.getByRole("alert")).toHaveText(/Die Karte konnte nicht geladen werden/);
    await expect.poll(() => positions).toBe(1);
    await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Aktualisieren" })).toBeEnabled();
    await expect(page.getByRole("link", { name: "Explore", exact: true })).toBeVisible();
    expect(errors).toEqual([]);
  } finally {
    releaseStories();
  }
});

test("zeigt bei einem nicht verfügbaren Ansichtsmodul eine verständliche Fehlermeldung", async ({ page }) => {
  await page.route("**/src/features/explore/ExplorePage.tsx*", (route) => route.abort());
  await page.goto("/explore");
  await expect(page.getByRole("alert")).toHaveText(/Die Ansicht konnte nicht geladen werden/);
  await expect(page.getByRole("link", { name: "Lagebild", exact: true })).toBeVisible();
});
