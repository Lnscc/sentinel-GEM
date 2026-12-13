import { expect, test } from "@playwright/test";

const picture = '<svg xmlns="http://www.w3.org/2000/svg" width="82" height="50"><rect width="82" height="50" fill="#13795b"/></svg>';

test("zeigt ein echtes Clusterbild vor zusätzlichen Metadaten und behält es beim Ergänzen", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.route("https://tiles.openfreemap.org/styles/liberty", (route) => route.fulfill({
    json: { version: 8, sources: {}, layers: [{ id: "background", type: "background", paint: { "background-color": "#dbeae3" } }] },
  }));
  const positions = [
    { id: "a", latitude: 0, longitude: 0 },
    { id: "b", latitude: .1, longitude: .1 },
    { id: "c", latitude: .2, longitude: .2 },
  ];
  let releaseAdditional!: () => void;
  const additionalReady = new Promise<void>((resolve) => { releaseAdditional = resolve; });
  const batches: string[][] = [];
  const images: string[] = [];
  await page.route("**/api/articles/*/thumbnail?*", (route) => {
    images.push(new URL(route.request().url()).pathname);
    return route.fulfill({ contentType: "image/svg+xml", body: picture });
  });
  await page.route("**/api/stories**", async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith("/map-positions")) return route.fulfill({ json: positions });
    if (url.pathname.endsWith("/map-markers")) {
      const ids = (url.searchParams.get("ids") ?? "").split(",");
      batches.push(ids);
      if (batches.length > 1) await additionalReady;
      return route.fulfill({ json: ids.map((id) => ({ id, title: id, imageUrl: `/api/articles/${positions.findIndex((position) => position.id === id) + 1}/thumbnail?v=${"a".repeat(64)}` })) });
    }
    return route.fulfill({ json: url.pathname === "/api/stories" ? { stories: [], total: 0 } : [] });
  });

  try {
    await page.goto("/?bounds=-20,-20,20,20", { waitUntil: "domcontentloaded" });
    const cluster = page.getByRole("button", { name: "Cluster mit 3 Ereignissen", exact: true });
    await expect(cluster).toBeVisible();
    await expect(cluster.locator("img")).toHaveCount(1);
    await expect(cluster.locator("img")).toHaveCSS("opacity", "1");
    expect(batches[0]).toHaveLength(1);
    await expect.poll(() => batches.length).toBe(2);
    expect(batches[1]).toHaveLength(2);
    expect(images).toHaveLength(1);
    const original = await cluster.elementHandle();
    const firstImage = await cluster.locator("img").elementHandle();
    await page.screenshot({ path: testInfo.outputPath("erstes-bild-vor-zusatzmetadaten.png") });

    releaseAdditional();
    await expect(cluster.locator("img")).toHaveCount(3);
    await expect.poll(() => images.length).toBe(3);
    expect(new Set(images).size).toBe(3);
    expect(await original!.evaluate((element) => element.isConnected)).toBe(true);
    expect(await firstImage!.evaluate((element) => element.isConnected)).toBe(true);
    await expect(cluster.locator("img").nth(2)).toHaveCSS("opacity", "1");
    await page.screenshot({ path: testInfo.outputPath("drei-bilder-ohne-neuladen.png") });
  } finally {
    releaseAdditional();
  }
});
