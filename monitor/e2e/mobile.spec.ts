import { expect, test, type Page } from "@playwright/test";

const headline = "Nachrichtenereignis".repeat(6);
const country = "Vereinigtes Königreich Großbritannien und Nordirland";
const stories = Array.from({ length: 4 }, (_, index) => ({
  id: `mobile-story-${index}`, state: "PUBLISHED",
  effectiveFrom: "2026-11-18T10:00:00Z", effectiveTo: "2026-11-18T11:00:00Z",
  location: { name: "London", countryCode: "UK", latitude: 51.5, longitude: index === 1 ? 12 : -3 },
  representativeArticle: {
    id: index + 1, title: `${headline} ${index + 1}`, domain: `${"nachrichten".repeat(8)}.example.com`,
    canonicalUrl: "https://example.com/article", firstSeenAt: "2026-11-18T10:00:00Z",
  },
  memberCount: 1, sourceCount: 1,
}));

test.use({ hasTouch: true });

async function mockLagebild(page: Page, clustered = false) {
  await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => route.fulfill({
    json: { version: 8, sources: {}, layers: [{ id: "background", type: "background", paint: { "background-color": "#dbeae3" } }] },
  }));
  await page.route("**/api/stories**", (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith("/countries")) return route.fulfill({ json: [{ code: "UK", name: country }] });
    if (url.pathname.endsWith("/map-positions")) return route.fulfill({
      json: stories.slice(0, clustered ? 2 : 1).map(({ id, location }) => ({ id, latitude: location.latitude, longitude: location.longitude })),
    });
    if (url.pathname.endsWith("/map-markers")) return route.fulfill({
      json: stories.map(({ id, representativeArticle }) => ({ id, title: representativeArticle.title, imageUrl: null })),
    });
    const selected = stories.find(({ id }) => url.pathname.endsWith(`/${id}`));
    if (selected) return route.fulfill({ json: { ...selected, members: [{ article: selected.representativeArticle }] } });
    if (url.searchParams.get("q") === "leer") return route.fulfill({ json: { stories: [], total: 0 } });
    if (url.searchParams.get("q") === "fehler") return route.fulfill({ status: 500, json: {} });
    return route.fulfill({ json: { stories, total: stories.length } });
  });
}

async function noHorizontalOverflow(page: Page) {
  for (const locator of [
    page.locator("html"), page.getByRole("main"), page.getByRole("form"),
    page.getByRole("region", { name: "Globales Lagebild", exact: true }),
    page.getByRole("complementary", { name: "Ereignisse und Details" }),
  ]) {
    expect(await locator.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
    const box = (await locator.boundingBox())!;
    expect(box.x).toBeGreaterThanOrEqual(0);
    expect(box.x + box.width).toBeLessThanOrEqual(page.viewportSize()!.width + 1);
  }
  const map = (await page.getByRole("region", { name: "Weltkarte", exact: true }).boundingBox())!;
  expect(map.width).toBeGreaterThan(250);
  expect(map.height).toBeGreaterThan(150);
}

for (const width of [360, 390, 768]) {
  test(`Mobile Kernabläufe und lange Inhalte bei ${width}px`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 844 });
    await mockLagebild(page);
    await page.goto("/");
    const list = page.getByRole("list", { name: "Gefilterte Ereignisse" });
    await expect(list.getByRole("listitem")).toHaveCount(4);
    const map = (await page.getByRole("region", { name: "Weltkarte", exact: true }).boundingBox())!;
    const panel = (await page.getByRole("complementary").boundingBox())!;
    expect(panel.y).toBeGreaterThanOrEqual(map.y + map.height - 1);

    const search = page.getByRole("searchbox", { name: "Suche" });
    await search.fill("Nachrichten".repeat(12));
    await expect(page).toHaveURL(/q=/);
    const countries = page.getByRole("combobox", { name: "Land", exact: true });
    await countries.tap();
    await page.getByRole("option", { name: country, exact: true }).tap();
    await expect(countries).toHaveValue(country);
    await page.getByRole("combobox", { name: "Zeitraum" }).tap();
    await page.getByRole("option", { name: "Letzte 6 Stunden" }).tap();
    await expect(page).toHaveURL(/hours=6/);
    await expect(page.getByRole("listbox")).toBeHidden();
    await expect(page.locator(".MuiPopover-root")).toHaveCount(0);
    await noHorizontalOverflow(page);
    await page.screenshot({ path: testInfo.outputPath("mobile-liste.png"), fullPage: true });

    const item = list.getByRole("listitem").nth(2);
    await item.scrollIntoViewIfNeeded();
    await page.evaluate(() => document.addEventListener("click", () => {
      document.documentElement.dataset.selectionScroll = String(window.scrollY);
    }, { once: true, capture: true }));
    let scrollBefore = await page.evaluate(() => window.scrollY);
    expect(scrollBefore).toBeGreaterThan(0);
    await item.tap();
    scrollBefore = await page.evaluate(() => Number(document.documentElement.dataset.selectionScroll));
    const back = page.getByRole("button", { name: /Alle Ereignisse/ });
    await expect(back).toBeInViewport();
    await expect(page.getByRole("heading", { name: "Zugehörige Artikel" })).toBeVisible();
    await expect(page).toHaveURL(/story=mobile-story-2/);
    await noHorizontalOverflow(page);
    await page.screenshot({ path: testInfo.outputPath("mobile-details.png"), fullPage: true });
    await back.tap();
    await expect(item).toBeInViewport();
    await expect.poll(() => page.evaluate(() => window.scrollY)).toBeCloseTo(scrollBefore, 0);
    await expect(page).toHaveURL(/country=UK/);
    await expect(page).toHaveURL(/hours=6/);
    await expect(search).toHaveValue("Nachrichten".repeat(12));
  });
}

test("Aktiver Kartenausschnitt und geöffnete Story überstehen den Formatwechsel", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await mockLagebild(page);
  await page.goto("/?q=London&country=UK&hours=6&bounds=-30,30,40,65");
  await page.getByRole("listitem").first().tap();
  await expect(page).toHaveURL(/story=mobile-story-0/);
  const back = page.getByRole("button", { name: /Alle Ereignisse/ });
  await expect(back).toBeInViewport();
  for (const size of [{ width: 844, height: 390 }, { width: 1024, height: 768 }, { width: 390, height: 844 }]) {
    await page.setViewportSize(size);
    await expect(page).toHaveURL(/story=mobile-story-0/);
    await expect(back).toBeVisible();
    await noHorizontalOverflow(page);
    await page.getByRole("region", { name: "Weltkarte", exact: true }).scrollIntoViewIfNeeded();
    const map = (await page.getByRole("region", { name: "Weltkarte", exact: true }).boundingBox())!;
    await expect.poll(() => page.locator("canvas").evaluate((element) => element.clientWidth)).toBeCloseTo(map.width, 0);
    await expect(page).toHaveURL(/story=mobile-story-0/);
  }
  await back.tap();
  await expect(page.getByRole("searchbox", { name: "Suche" })).toHaveValue("London");
  await expect(page.getByRole("combobox", { name: "Land", exact: true })).toHaveValue(country);
  await expect(page).toHaveURL(/hours=6/);
  await expect(page).toHaveURL(/bounds=/);
  await page.screenshot({ path: testInfo.outputPath("mobile-formatwechsel.png"), fullPage: true });
});

test("Filteränderungen aus geöffneten Details behalten den Eingabefokus", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await mockLagebild(page);
  await page.goto("/");
  await page.getByRole("listitem").first().tap();
  await expect(page.getByRole("button", { name: /Alle Ereignisse/ })).toBeInViewport();
  const search = page.getByRole("searchbox", { name: "Suche" });
  await search.tap();
  await search.pressSequentially("London");
  await expect(search).toHaveValue("London");
  await expect(search).toBeFocused();
  await expect(search).toBeInViewport();
  await expect(page).not.toHaveURL(/story=/);
});

test("Kartencluster, Marker, Verschieben und Pinch-Zoom funktionieren per Touch", async ({ page, context }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await mockLagebild(page, true);
  await page.goto("/");
  const cluster = page.getByRole("button", { name: "Cluster mit 2 Ereignissen", exact: true });
  await cluster.tap();
  await expect(page).toHaveURL(/bounds=/);
  const marker = page.getByRole("button", { name: `Ereignis: ${stories[0].representativeArticle.title}`, exact: true });
  await marker.tap();
  await expect(page.getByRole("button", { name: /Alle Ereignisse/ })).toBeInViewport();
  await expect(page).toHaveURL(/story=mobile-story-0/);
  await page.getByRole("button", { name: /Alle Ereignisse/ }).tap();
  const map = page.getByRole("region", { name: "Weltkarte", exact: true });
  await map.scrollIntoViewIfNeeded();
  const box = (await page.locator("canvas").boundingBox())!;
  const x = box.x + box.width * .5;
  const y = box.y + box.height * .8;
  const client = await context.newCDPSession(page);
  const touch = (id: number, x: number, y: number) => ({ id, x, y, radiusX: 2, radiusY: 2, force: 1 });
  let bounds = new URL(page.url()).searchParams.get("bounds");
  await client.send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [touch(0, x, y)] });
  for (let step = 1; step <= 8; step++) {
    await client.send("Input.dispatchTouchEvent", { type: "touchMove", touchPoints: [touch(0, x + step * 8, y)] });
    await page.waitForTimeout(20);
  }
  await client.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  await expect.poll(() => new URL(page.url()).searchParams.get("bounds")).not.toBe(bounds);
  const longitudeSpan = () => {
    const [west, , east] = new URL(page.url()).searchParams.get("bounds")!.split(",").map(Number);
    return (east - west + 360) % 360;
  };
  const spanBeforePinch = longitudeSpan();
  await client.send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [touch(0, x - 25, y), touch(1, x + 25, y)] });
  for (let step = 1; step <= 8; step++) {
    const spread = 25 + step * 6;
    await client.send("Input.dispatchTouchEvent", { type: "touchMove", touchPoints: [touch(0, x - spread, y), touch(1, x + spread, y)] });
    await page.waitForTimeout(20);
  }
  await client.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  await expect.poll(longitudeSpan).toBeLessThan(spanBeforePinch * .8);
  await client.detach();
});

test("Hauptnavigation, Explore und Statistik bleiben bei 360px nutzbar", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await mockLagebild(page);
  await page.route("**/api/explore/**", (route) => route.fulfill({ json: route.request().url().includes("/countries")
    ? [{ code: "UK", name: country }]
    : {
      items: [{ id: stories[0].id, title: headline, domain: "example.com", locationName: country,
        startedAt: stories[0].effectiveFrom, lastSeenAt: stories[0].effectiveTo, articleCount: 1 }],
      total: 1, page: 1, pageSize: 50, availableFrom: stories[0].effectiveFrom, availableTo: stories[0].effectiveTo,
    } }));
  await page.route("**/api/statistics?**", (route) => route.fulfill({ json: {
    generatedAt: stories[0].effectiveTo,
    period: { from: stories[0].effectiveFrom, to: stories[0].effectiveTo },
    visibleVersion: "story-version-with-a-long-name-for-small-screens",
    metrics: [{ id: "articles", group: "inventory", label: "Artikel", value: 123456, unit: "Artikel", scope: "INVENTORY",
      definition: "Gespeicherte Artikel aller Quellen.", from: null, to: null, unavailableReason: null }],
    recentRuns: [{ kind: "IMPORT", status: "COMPLETED", startedAt: stories[0].effectiveFrom, completedAt: stories[0].effectiveTo }],
  } }));
  await page.goto("/");
  const navigation = page.getByRole("navigation", { name: "Hauptnavigation" });
  await navigation.getByRole("link", { name: "Explore", exact: true }).tap();
  const result = page.getByRole("link", { name: headline, exact: true });
  await expect(result).toBeVisible();
  await page.getByRole("combobox", { name: "Land am primären Story-Ort" }).selectOption("UK");
  await page.getByRole("button", { name: "Suchen", exact: true }).tap();
  await expect(page).toHaveURL(/country=UK/);
  await result.tap();
  await expect(page.getByRole("button", { name: /Zurück zu den Suchergebnissen/ })).toBeVisible();
  await page.getByRole("button", { name: /Zurück zu den Suchergebnissen/ }).tap();
  await expect(result).toBeInViewport();
  expect(await page.getByRole("main").evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
  expect(await page.locator("html").evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
  await page.screenshot({ path: testInfo.outputPath("mobile-explore.png"), fullPage: true });

  await navigation.getByRole("link", { name: "Statistik", exact: true }).tap();
  await expect(page.getByText("123.456", { exact: true })).toBeVisible();
  expect(await page.getByRole("main").evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
  expect(await page.locator("html").evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
  const table = page.getByRole("table", { name: "Verarbeitungsläufe" });
  await table.scrollIntoViewIfNeeded();
  await expect(page.getByText("COMPLETED", { exact: true })).toBeVisible();
  await page.screenshot({ path: testInfo.outputPath("mobile-statistik.png"), fullPage: true });
});

test("Lade-, Leer- und Fehlerzustände bleiben bei 360px erreichbar", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await mockLagebild(page);
  let release!: () => void;
  const ready = new Promise<void>((resolve) => { release = resolve; });
  await page.route("**/api/stories?**", async (route) => {
    if (new URL(route.request().url()).searchParams.get("q") !== "laden") return route.fallback();
    await ready;
    return route.fulfill({ json: { stories, total: stories.length } });
  });
  await page.goto("/?q=laden");
  await expect(page.getByText(/Aktualisierung läuft/)).toBeVisible();
  await noHorizontalOverflow(page);
  release();
  await expect(page.getByRole("listitem")).toHaveCount(4);
  const search = page.getByRole("searchbox", { name: "Suche" });
  await search.fill("leer");
  await expect(page.getByText("Kein Ereignis passt zu diesen Filtern.")).toBeVisible();
  await noHorizontalOverflow(page);
  await search.fill("fehler");
  await expect(page.getByRole("alert")).toContainText("HTTP 500");
  await noHorizontalOverflow(page);
  await page.screenshot({ path: testInfo.outputPath("mobile-fehler.png"), fullPage: true });
  await page.getByRole("button", { name: "Filter löschen", exact: true }).tap();
  await expect(page.getByRole("listitem")).toHaveCount(4);
  await expect(page.getByRole("alert")).toHaveCount(0);
});
