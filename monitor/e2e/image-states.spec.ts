import { expect, test } from "@playwright/test";

const picture = '<svg xmlns="http://www.w3.org/2000/svg" width="160" height="90"><rect width="160" height="90" fill="#13795b"/><circle cx="80" cy="45" r="24" fill="#e9c46a"/></svg>';
const now = new Date().toISOString();
const article = { id: 1, title: "Ereignis mit Bild", domain: "example.org", canonicalUrl: "https://example.org/news", firstSeenAt: now, mainImageUrl: "https://images.example.org/list.svg" };
const story = { id: "picture", state: "PUBLISHED", effectiveFrom: now, effectiveTo: now, representativeArticle: article, location: null, memberCount: 1, sourceCount: 1 };

test.beforeEach(async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => route.fulfill({
    json: { version: 8, sources: {}, layers: [{ id: "background", type: "background", paint: { "background-color": "#dbeae3" } }] },
  }));
});

test("unterscheidet Laden, Bild und fehlende Quelle in Liste und Details", async ({ page }, testInfo) => {
  let releaseList!: () => void;
  let releaseDetail!: () => void;
  const listReady = new Promise<void>((resolve) => { releaseList = resolve; });
  const detailReady = new Promise<void>((resolve) => { releaseDetail = resolve; });
  await page.route("https://images.example.org/list.svg", async (route) => {
    await listReady;
    await route.fulfill({ contentType: "image/svg+xml", body: picture });
  });
  await page.route("https://images.example.org/detail.svg", async (route) => {
    await detailReady;
    await route.abort();
  });
  await page.route("**/api/stories**", (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === "/api/stories/picture") return route.fulfill({ json: { ...story, representativeArticle: { ...article, mainImageUrl: "https://images.example.org/detail.svg" }, members: [{ article }] } });
    if (url.pathname !== "/api/stories") return route.fulfill({ json: [] });
    return route.fulfill({ json: { stories: [story, { ...story, id: "missing", representativeArticle: { ...article, title: "Ereignis ohne Bild", mainImageUrl: null } }], total: 2 } });
  });
  await page.goto("/", { waitUntil: "domcontentloaded" });
  const list = page.getByRole("list", { name: "Gefilterte Ereignisse" });
  const first = list.getByRole("listitem").first();
  await expect(first.getByRole("img", { name: "Bild wird geladen" })).toBeVisible();
  await expect(list.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible();
  const initialFrame = await first.locator(".story-image").boundingBox();
  await page.screenshot({ path: testInfo.outputPath("liste-laedt.png") });
  releaseList();
  await expect(first.getByRole("img", { name: "Bild wird geladen" })).toHaveCount(0);
  await expect(first.locator("img")).toHaveCSS("opacity", "1");
  expect(await first.locator(".story-image").boundingBox()).toEqual(initialFrame);
  await first.click();
  await expect(page.getByRole("heading", { name: "Zugehörige Artikel" })).toBeVisible();
  await expect(page.getByRole("img", { name: "Bild wird geladen" })).toBeVisible();
  const detailFrame = await page.locator(".story-image").boundingBox();
  await page.screenshot({ path: testInfo.outputPath("details-laedt.png") });
  releaseDetail();
  await expect(page.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible();
  await expect(page.getByRole("img", { name: "Bild wird geladen" })).toHaveCount(0);
  await expect(page.locator(".story-image img")).toBeHidden();
  expect(await page.locator(".story-image").boundingBox()).toEqual(detailFrame);
  await page.screenshot({ path: testInfo.outputPath("details-fehler.png") });
  await page.getByRole("button", { name: /Alle Ereignisse/ }).click();
  await expect(list.getByRole("heading", { name: "Ereignis mit Bild" })).toBeVisible();
});

test("zeigt die Bildzustände auch an Kartenmarkern und Clusterkarten", async ({ page }, testInfo) => {
  let releaseImages!: () => void;
  const ready = new Promise<void>((resolve) => { releaseImages = resolve; });
  const positions = [
    { id: "single", latitude: 0, longitude: -80 },
    { id: "cluster-a", latitude: 0, longitude: 40 },
    { id: "cluster-b", latitude: .1, longitude: 40.1 },
    { id: "cluster-c", latitude: .2, longitude: 40.2 },
  ];
  await page.route("**/api/articles/*/thumbnail?*", async (route) => {
    await ready;
    if (new URL(route.request().url()).pathname.includes("/3/")) return route.fulfill({ status: 502 });
    await route.fulfill({ contentType: "image/svg+xml", body: picture });
  });
  await page.route("**/api/stories**", (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith("/map-positions")) return route.fulfill({ json: positions });
    if (url.pathname.endsWith("/map-markers")) return route.fulfill({ json: positions.map((position, index) => ({ id: position.id, title: position.id, imageUrl: index === 3 ? null : `/api/articles/${index + 1}/thumbnail?v=${"a".repeat(64)}` })) });
    return route.fulfill({ json: url.pathname === "/api/stories" ? { stories: [], total: 0 } : [] });
  });
  await page.goto("/?bounds=-120,-40,100,50", { waitUntil: "domcontentloaded" });
  const single = page.getByRole("button", { name: "Ereignis: single", exact: true });
  const cluster = page.getByRole("button", { name: "Cluster mit 3 Ereignissen", exact: true });
  await expect(single.getByRole("img", { name: "Bild wird geladen" })).toBeVisible();
  await expect(cluster.getByRole("img", { name: "Bild wird geladen" }).first()).toBeVisible();
  await page.screenshot({ path: testInfo.outputPath("karte-laedt.png") });
  releaseImages();
  await expect(single.getByRole("img", { name: "Bild wird geladen" })).toHaveCount(0);
  await expect(single.locator("img")).toHaveCSS("opacity", "1");
  await expect(cluster.getByRole("img", { name: "Bild wird geladen" })).toHaveCount(0);
  await expect(cluster.getByRole("img", { name: "Kein Bild verfügbar" })).toHaveCount(2);
  await expect(cluster.locator("img")).toHaveCount(1);
  await page.screenshot({ path: testInfo.outputPath("karte-geladen-und-fehlend.png") });
});
