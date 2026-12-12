import { expect, test } from "@playwright/test";

const firstPage = { stories: [{
  id: "first", effectiveFrom: "2026-12-12T10:00:00Z", effectiveTo: "2026-12-12T11:00:00Z",
  representativeArticle: { title: "Erstes nutzbares Ereignis", domain: "example.org", mainImageUrl: null },
  location: null, memberCount: 1, sourceCount: 1,
}], total: 1 };

test("priorisiert Ereignisse vor Kartenabrufen und bleibt bei verzögertem Kartenmodul bedienbar", async ({ page }) => {
  let releaseStories!: () => void;
  let releaseMap!: () => void;
  const storiesReady = new Promise<void>((resolve) => { releaseStories = resolve; });
  const mapReady = new Promise<void>((resolve) => { releaseMap = resolve; });
  let maps = 0;
  let countries = 0;
  let mapModules = 0;
  await page.route("**/src/features/live-map/LiveMap.tsx*", async (route) => {
    mapModules++;
    await mapReady;
    await route.continue();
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
  await page.goto("/", { waitUntil: "domcontentloaded" });
  await expect(page.getByRole("heading", { name: "Priorisierte Ereignisse" })).toBeVisible();
  expect(maps).toBe(0);
  expect(countries).toBe(0);
  expect(mapModules).toBe(0);

  releaseStories();
  await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
  await expect.poll(() => mapModules).toBe(1);
  await expect(page.getByText("Karte wird vorbereitet …")).toBeVisible();
  await expect(page.getByRole("button", { name: "Aktualisieren" })).toBeEnabled();
  expect(countries).toBe(0);
  expect(await page.locator("canvas").count()).toBe(0);

  releaseMap();
  await expect(page.getByLabel("Interaktive Weltkarte der aktuellen Ereignisse")).toBeVisible();
  expect(maps).toBe(1);
});

test("erhält Ereignisse und Navigation bei einem nicht verfügbaren Kartenmodul", async ({ page }) => {
  await page.route("**/src/features/live-map/LiveMap.tsx*", (route) => route.abort());
  await page.route("**/api/stories**", (route) => route.fulfill({
    json: new URL(route.request().url()).pathname === "/api/stories" ? firstPage : [],
  }));
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Erstes nutzbares Ereignis" })).toBeVisible();
  await expect(page.getByRole("alert")).toHaveText(/Die Karte konnte nicht geladen werden/);
  await expect(page.getByRole("button", { name: "Aktualisieren" })).toBeEnabled();
  await expect(page.getByRole("link", { name: "Explore", exact: true })).toBeVisible();
});

test("zeigt bei einem nicht verfügbaren Ansichtsmodul eine verständliche Fehlermeldung", async ({ page }) => {
  await page.route("**/src/features/explore/ExplorePage.tsx*", (route) => route.abort());
  await page.goto("/explore");
  await expect(page.getByRole("alert")).toHaveText(/Die Ansicht konnte nicht geladen werden/);
  await expect(page.getByRole("link", { name: "Lagebild", exact: true })).toBeVisible();
});
