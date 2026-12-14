import { expect, test, type Page } from "@playwright/test";

const first = { id: "preview", latitude: 20, longitude: 0 };
const second = { id: "second", latitude: 20.01, longitude: .01 };
const third = { id: "third", latitude: 20.02, longitude: .02 };
const thumbnail = (id: number, revision = "a") => `/api/articles/${id}/thumbnail?v=${revision.repeat(64)}`;

async function fixtures(page: Page, full: () => typeof first[], options: {
  fail?: boolean; preview?: boolean; title?: string; revision?: () => string; metadataReady?: Promise<void>; metadataFail?: boolean;
} = {}) {
  let release!: () => void;
  const ready = new Promise<void>((resolve) => { release = resolve; });
  const metadata: string[][] = [];
  const images: string[] = [];
  let positionRequests = 0;
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => route.fulfill({
    json: { version: 8, sources: {}, layers: [{ id: "background", type: "background", paint: { "background-color": "#dbeae3" } }] },
  }));
  await page.route("**/api/articles/*/thumbnail?*", (route) => {
    const url = new URL(route.request().url());
    images.push(url.pathname + url.search);
    return route.fulfill({ contentType: "image/svg+xml", body: '<svg xmlns="http://www.w3.org/2000/svg" width="152" height="88"><rect width="152" height="88" fill="#13795b"/></svg>' });
  });
  await page.route("**/api/stories**", async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith("/countries")) return route.fulfill({ json: [] });
    if (url.pathname.endsWith("/map-positions")) {
      positionRequests++;
      if (positionRequests === 1) await ready;
      return route.fulfill(options.fail ? { status: 500, json: {} } : { json: full() });
    }
    if (url.pathname.endsWith("/map-markers")) {
      const ids = (url.searchParams.get("ids") ?? "").split(",");
      metadata.push(ids);
      await options.metadataReady;
      if (options.metadataFail) return route.fulfill({ status: 500, json: {} });
      return route.fulfill({ json: [first, second, third].filter(({ id }) => ids.includes(id)).map(({ id }) => ({
        id, title: id === first.id ? options.title ?? "Frühe Vorschau" : id,
        imageUrl: thumbnail(id === first.id ? 1 : id === second.id ? 2 : 3, options.revision?.() ?? "a"),
      })) });
    }
    const now = new Date().toISOString();
    return route.fulfill({ json: { stories: [{
      id: first.id, effectiveFrom: now, effectiveTo: now, location: null,
      representativeArticle: { title: "Frühe Vorschau", domain: "example.org", mainImageUrl: null },
      memberCount: 1, sourceCount: 1,
      ...(options.preview === false ? {} : { mapPreview: { latitude: first.latitude, longitude: first.longitude, imageUrl: thumbnail(1) } }),
    }], total: 1 } });
  });
  return { release, metadata, images };
}

test("zeigt ein echtes Vorschaubild vor den vollständigen Positionen und ergänzt danach drei Clusterbilder", async ({ page }, testInfo) => {
  const state = await fixtures(page, () => [first, second, third]);
  try {
    await page.goto("/", { waitUntil: "domcontentloaded" });
    const preview = page.getByRole("button", { name: "Ereignis: Frühe Vorschau", exact: true });
    await expect(preview.locator("img")).toHaveCSS("opacity", "1");
    await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toBeVisible();
    expect(state.metadata).toEqual([]);
    expect(state.images).toEqual([thumbnail(1)]);
    await page.screenshot({ path: testInfo.outputPath("map-preview-before-full.png") });
    state.release();
    const cluster = page.getByRole("button", { name: "Cluster mit 3 Ereignissen", exact: true });
    await expect(cluster.locator("img")).toHaveCount(3);
    for (const image of await cluster.locator("img").all()) await expect(image).toHaveCSS("opacity", "1");
    await expect(preview).toHaveCount(0);
    await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
    expect(new Set(state.images)).toEqual(new Set([thumbnail(1), thumbnail(2), thumbnail(3)]));
    expect(new Set(state.metadata.flat())).toEqual(new Set([first.id, second.id, third.id]));
    await page.screenshot({ path: testInfo.outputPath("map-preview-after-full.png") });
  } finally { state.release(); }
});

test("erhält dasselbe Bildelement bei identischer Vollantwort und erneuert Metadaten beim Refresh", async ({ page }) => {
  let revision = "a";
  const state = await fixtures(page, () => [first], { title: "Aktueller Titel", revision: () => revision });
  try {
    await page.goto("/", { waitUntil: "domcontentloaded" });
    const marker = page.getByRole("button", { name: "Ereignis: Frühe Vorschau", exact: true });
    await expect(marker.locator("img")).toHaveCSS("opacity", "1");
    const original = await marker.locator("img").elementHandle();
    expect(state.metadata).toEqual([]);
    state.release();
    const completeMarker = page.getByRole("button", { name: "Ereignis: Aktueller Titel", exact: true });
    await expect(completeMarker).toBeVisible();
    expect(state.metadata).toHaveLength(1);
    await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
    expect(await original!.evaluate((image) => image.isConnected)).toBe(true);
    expect(state.images).toEqual([thumbnail(1)]);
    revision = "b";
    await page.getByRole("button", { name: "Aktualisieren", exact: true }).click();
    await expect(completeMarker.locator("img")).toHaveAttribute("data-source", thumbnail(1, "b"));
    await expect(completeMarker.locator("img")).toHaveCSS("opacity", "1");
    expect(state.images).toEqual([thumbnail(1), thumbnail(1, "b")]);
  } finally { state.release(); }
});

for (const fail of [false, true]) {
  test(`erhält gültige Vorschaubilder während anderer Vollkartencluster auf Metadaten wartet (Fehler: ${fail})`, async ({ page }) => {
    let releaseMetadata!: () => void;
    const metadataReady = new Promise<void>((resolve) => { releaseMetadata = resolve; });
    // Keep the preview ID and coordinates, but make a different story the first cluster leaf.
    const state = await fixtures(page, () => [second, first, third], { metadataReady, metadataFail: fail });
    try {
      await page.goto("/", { waitUntil: "domcontentloaded" });
      const marker = page.getByRole("button", { name: "Ereignis: Frühe Vorschau", exact: true });
      await expect(marker.locator("img")).toHaveCSS("opacity", "1");
      const original = await marker.locator("img").elementHandle();
      state.release();
      await expect.poll(() => state.metadata.length).toBe(1);
      await expect(marker).toBeVisible();
      expect(await original!.evaluate((image) => image.isConnected)).toBe(true);
      await expect(page.getByText("Kartenbilder werden aktualisiert …", { exact: true })).toBeVisible();
      releaseMetadata();
      if (fail) {
        await expect(page.getByRole("alert")).toContainText("Die Kartenbilder konnten nicht geladen werden. HTTP 500");
        await expect(marker.locator("img")).toHaveCSS("opacity", "1");
        expect(await original!.evaluate((image) => image.isConnected)).toBe(true);
      } else {
        const cluster = page.getByRole("button", { name: "Cluster mit 3 Ereignissen", exact: true });
        await expect(cluster.locator("img")).toHaveCount(3);
        for (const image of await cluster.locator("img").all()) await expect(image).toHaveCSS("opacity", "1");
        await expect(marker).toHaveCount(0);
        await expect(page.getByText("Kartenbilder werden aktualisiert …", { exact: true })).toHaveCount(0);
      }
    } finally { state.release(); releaseMetadata(); }
  });
}

for (const moved of [false, true]) {
test(`entfernt ${moved ? "verschobene" : "ausgeschlossene"} Previewmarker vor gehaltenen oder fehlgeschlagenen Vollkarten-Metadaten`, async ({ page }) => {
  let releaseMetadata!: () => void;
  const metadataReady = new Promise<void>((resolve) => { releaseMetadata = resolve; });
  const replacement = moved ? { ...first, longitude: 10 } : second;
  const state = await fixtures(page, () => [replacement], { metadataReady, metadataFail: true });
  try {
    await page.goto("/", { waitUntil: "domcontentloaded" });
    const obsolete = page.getByRole("button", { name: "Ereignis: Frühe Vorschau", exact: true });
    await expect(obsolete.locator("img")).toHaveCSS("opacity", "1");
    state.release();
    await expect.poll(() => state.metadata).toEqual([[replacement.id]]);
    await expect(obsolete).toHaveCount(0);
    await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
    expect(state.images).toEqual([thumbnail(1)]);
    releaseMetadata();
    await expect(page.getByRole("alert")).toContainText("Die Kartenbilder konnten nicht geladen werden. HTTP 500");
    await expect(page.locator(".live-map-marker")).toHaveCount(0);
    await expect(page.getByRole("heading", { name: "Frühe Vorschau", exact: true })).toBeVisible();
  } finally { state.release(); releaseMetadata(); }
});
}

for (const fail of [false, true]) {
  test(`entfernt die Vorschau bei einer ${fail ? "fehlgeschlagenen" : "erfolgreich leeren"} Vollantwort`, async ({ page }) => {
    const state = await fixtures(page, () => [], { fail });
    try {
      await page.goto("/", { waitUntil: "domcontentloaded" });
      const marker = page.getByRole("button", { name: "Ereignis: Frühe Vorschau", exact: true });
      await expect(marker.locator("img")).toHaveCSS("opacity", "1");
      state.release();
      await expect(marker).toHaveCount(0);
      await expect(page.getByText("Vollständige Karte wird geladen …", { exact: true })).toHaveCount(0);
      if (fail) await expect(page.getByRole("alert")).toContainText("Kartenereignisse");
      expect(state.metadata).toEqual([]);
    } finally { state.release(); }
  });
}

test("bleibt ohne optionales Vorschaufeld mit bisherigen Serverversionen kompatibel", async ({ page }) => {
  const state = await fixtures(page, () => [first], { preview: false });
  try {
    await page.goto("/", { waitUntil: "domcontentloaded" });
    await expect(page.getByRole("heading", { name: "Frühe Vorschau", exact: true })).toBeVisible();
    await expect(page.getByLabel("Interaktive Weltkarte der aktuellen Ereignisse")).toBeVisible();
    expect(state.images).toEqual([]);
    expect(state.metadata).toEqual([]);
    state.release();
    await expect(page.getByRole("button", { name: "Ereignis: Frühe Vorschau", exact: true }).locator("img")).toHaveCSS("opacity", "1");
    expect(state.metadata).toEqual([[first.id]]);
  } finally { state.release(); }
});
