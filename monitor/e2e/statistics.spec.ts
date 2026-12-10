import { expect, test } from "@playwright/test";
import type { OperationsStatisticsReport, StatisticMetric } from "../src/features/statistics/statisticsTypes";

const from = "2026-11-17T12:00:00Z";
const to = "2026-11-18T12:00:00Z";
const report = {
  generatedAt: to,
  period: { from, to },
  visibleVersion: "story-mvp-title-embedding-24h-v1.3.0",
  metrics: [
    { id: "articles", group: "inventory", label: "Artikel", value: 123456, unit: "Artikel", scope: "INVENTORY", definition: "Gespeicherte Artikel aller Quellen, unabhängig vom gewählten Zeitraum.", from: null, to: null, unavailableReason: null },
    { id: "sources", group: "inventory", label: "Quellen", value: 523, unit: "Domains", scope: "INVENTORY", definition: "Unterschiedliche Domains der gespeicherten Artikel.", from: null, to: null, unavailableReason: null },
    { id: "incoming", group: "processing", label: "Neue Artikel", value: 2789, unit: "Artikel", scope: "PERIOD", definition: "Im Zeitraum erstmals in der Datenbank erfasste Artikel.", from, to, unavailableReason: null },
    { id: "calls", group: "effort", label: "Embedding-Aufrufe", value: 87, unit: "Aufrufe", scope: "RUNTIME", definition: "Tatsächliche Provider-Aufrufe seit Beginn der Laufzeitmessung.", from, to, unavailableReason: null },
    { id: "tokens", group: "effort", label: "Tokenverbrauch", value: null, unit: "Token", scope: "RUNTIME", definition: "Nur vom Provider gemeldeter Tokenverbrauch.", from, to, unavailableReason: "Vor Beginn der Messung wurden keine Tokenwerte erfasst." },
    { id: "cost", group: "effort", label: "Geschätzte Kosten", value: null, unit: "USD", scope: "RUNTIME", definition: "Kosten nur mit nachvollziehbarem Tarif schätzen.", from, to, unavailableReason: "Kein Tarif hinterlegt." },
  ],
  recentRuns: [{ kind: "IMPORT", status: "COMPLETED", startedAt: "2026-11-18T11:55:00Z", completedAt: "2026-11-18T11:56:00Z" }, { kind: "STORY", status: "RUNNING", startedAt: "2026-11-18T11:57:00Z", completedAt: null }],
};

function operations(): OperationsStatisticsReport {
  const metric = (id: string, label: string, value: number | null, unit = "Bytes", group = "storage"): StatisticMetric => ({
    id, label, value, unit, group, scope: "INVENTORY", from: null, to,
    definition: "Aktueller Messwert der Datenbank oder ihres Datenträgers.", unavailableReason: value === null ? "Messpfad nicht konfiguriert." : null,
  });
  const gib = 1024 ** 3;
  return {
    measuredAt: to, lastAttemptAt: to, stale: false, unavailableReason: null,
    metrics: [
      metric("databaseBytes", "Datenbank gesamt", 8 * gib),
      metric("databaseDataBytes", "Daten einschließlich TOAST", 6 * gib),
      metric("databaseIndexBytes", "Indizes", 2 * gib),
      metric("gdeltBytes", "GDELT-Roh-/Fachdaten", 2 * gib),
      metric("articleBytes", "Artikel", gib),
      metric("embeddingBytes", "Embeddings", gib),
      metric("storyBytes", "Stories und Snapshots", 4 * gib),
      metric("diskTotalBytes", "Datenträger gesamt", 40 * gib),
      metric("diskUsedBytes", "Datenträger belegt", 20 * gib),
      metric("diskAvailableBytes", "Datenträger verfügbar", 18 * gib),
      metric("diskUsedPercent", "Datenträgerauslastung", 50, "%"),
      { ...metric("lastImportAge", "Alter des letzten erfolgreichen Imports", 180, "Sekunden", "freshness"), from: "2026-11-18T11:57:00Z" },
      { ...metric("lastStoryAge", "Alter des letzten erfolgreichen Story-Laufs", 300, "Sekunden", "freshness"), from: "2026-11-18T11:55:00Z" },
    ],
    storageHistory: Array.from({ length: 10 }, (_, index) => ({
      measuredAt: new Date(Date.parse(to) - (9 - index) * 5 * 60_000).toISOString(),
      databaseBytes: index === 4 ? null : (7.5 + index * 0.05) * gib,
      diskTotalBytes: 40 * gib, diskUsedBytes: (19.5 + index * 0.05) * gib, diskAvailableBytes: (18.5 - index * 0.05) * gib,
    })),
    cleanups: [
      { id: "data", label: "Sieben-Tage-Bereinigung", enabled: true, measuredAt: to, lastSuccessAt: "2026-11-18T11:59:00Z", eligible: 0, protectedRows: 12, capped: false, definition: "Abgelaufene Artikel; laufende Verarbeitung bleibt geschützt.", unavailableReason: null },
      { id: "payload", label: "Payload-Bereinigung", enabled: true, measuredAt: to, lastSuccessAt: null, eligible: 10000, protectedRows: 20, capped: true, definition: "Begrenzte Messung abgelaufener Rohdaten.", unavailableReason: null },
      { id: "snapshot", label: "Snapshot-Verdichtung", enabled: false, measuredAt: to, lastSuccessAt: null, eligible: null, protectedRows: null, capped: false, definition: "Geschützte Veröffentlichungsstände bleiben erhalten.", unavailableReason: "Messung derzeit nicht verfügbar." },
    ],
  };
}

test("Hauptmenü öffnet Statistik per Tastatur und markiert den aktuellen Bereich", async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 750 });
  await page.route("**/api/explore/**", (route) => route.fulfill({
    json: route.request().url().includes("/countries")
      ? []
      : { items: [], total: 0, page: 1, pageSize: 50, availableFrom: null, availableTo: null },
  }));
  await page.route("**/api/statistics?**", (route) => route.fulfill({ json: report }));

  await page.goto("/explore");
  const menu = page.getByRole("navigation", { name: "Hauptnavigation" });
  const explore = menu.getByRole("link", { name: "Explore" });
  const statistics = menu.getByRole("link", { name: "Statistik" });
  await expect(menu.getByRole("link", { name: "Lagebild" })).toHaveAttribute("href", "/");
  await expect(explore).toHaveAttribute("aria-current", "page");
  await explore.focus();
  await page.keyboard.press("Tab");
  await expect(statistics).toBeFocused();
  await expect(statistics).toHaveCSS("outline-style", "solid");
  await page.keyboard.press("Enter");
  await expect(page.getByRole("heading", { name: "Statistik", exact: true })).toBeVisible();
  await expect(statistics).toHaveAttribute("aria-current", "page");
  await expect(explore).not.toHaveAttribute("aria-current");
});

for (const width of [800, 1280]) {
  test(`Statistik direkt bei ${width}px öffnen und aktualisieren`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 900 });
    let requests = 0;
    let expectedHours = "24";
    await page.route("**/api/statistics?**", async (route) => {
      requests++;
      const parameters = new URL(route.request().url()).searchParams;
      expect(parameters.get("hours")).toBe(expectedHours);
      expect(parameters.has("to")).toBe(false);
      await route.fulfill({ json: report });
    });
    await page.goto("/statistics");
    await expect(page.getByRole("heading", { name: "Statistik", exact: true })).toBeVisible();
    await expect(page.getByText("123.456", { exact: true })).toBeVisible();
    await expect(page.getByText("Nicht verfügbar", { exact: true })).toHaveCount(2);
    await expect(page.getByText("Kein Tarif hinterlegt.", { exact: false })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Bestand", exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Zeitraum", exact: true })).toBeVisible();
    expect(await page.locator("html").evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
    await page.screenshot({ path: testInfo.outputPath("statistik.png"), fullPage: true });
    expectedHours = "168";
    await page.getByRole("combobox", { name: "Zeitraum", exact: true }).selectOption("168");
    await expect(page.getByText("123.456", { exact: true })).toBeVisible();
    const requestsBeforeRefresh = requests;
    await page.getByRole("button", { name: "Aktualisieren", exact: true }).click();
    await expect(page.getByRole("button", { name: "Aktualisieren", exact: true })).toBeEnabled();
    expect(requests).toBe(requestsBeforeRefresh + 1);
    await page.getByRole("heading", { name: "Letzte Verarbeitungsläufe", exact: true }).scrollIntoViewIfNeeded();
    await expect(page.getByText("COMPLETED", { exact: true })).toBeVisible();
    await expect(page.getByText("Nicht abgeschlossen", { exact: true })).toBeVisible();
  });
}

test("Ladefehler anzeigen, erneut laden und leeren Zeitraum erklären", async ({ page }) => {
  let fail = true;
  await page.route("**/api/statistics?**", (route) => fail
    ? route.fulfill({ status: 503, json: { code: "statistics_unavailable", message: "Statistics could not be loaded" } })
    : route.fulfill({ json: { ...report, recentRuns: [], metrics: report.metrics.map((metric) => metric.id === "incoming" ? { ...metric, value: 0 } : metric) } }));
  await page.goto("/statistics");
  await expect(page.getByRole("alert")).toContainText("HTTP 503");
  await expect(page.getByText("123.456", { exact: true })).toHaveCount(0);
  await page.screenshot({ path: test.info().outputPath("statistik-fehler.png") });
  fail = false;
  await page.getByRole("button", { name: "Erneut versuchen" }).click();
  await expect(page.getByText("0", { exact: true })).toBeVisible();
  await page.getByText("Keine Verarbeitungsläufe in diesem Zeitraum vorhanden.").scrollIntoViewIfNeeded();
  await expect(page.getByText("Keine Verarbeitungsläufe in diesem Zeitraum vorhanden.")).toBeVisible();
  await expect(page.getByRole("alert")).toHaveCount(0);
});

for (const width of [390, 1280]) {
  test(`Betriebszustand und Speicherverlauf bei ${width}px`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 900 });
    await page.route("**/api/statistics?**", (route) => route.fulfill({ json: { ...report, operations: operations() } }));
    await page.goto("/statistics");
    const storage = page.getByRole("region", { name: "Speicherbelegung", exact: true });
    await storage.scrollIntoViewIfNeeded();
    await expect(storage.getByText("8 GiB", { exact: true })).toBeVisible();
    await expect(storage.getByText("40 GiB", { exact: true })).toBeVisible();
    expect(await page.locator("html").evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
    await page.screenshot({ path: testInfo.outputPath("speicherbelegung.png") });
    const history = page.getByRole("region", { name: "Speicherverlauf", exact: true });
    await history.scrollIntoViewIfNeeded();
    await expect(history.getByRole("img")).toBeVisible();
    await history.locator("summary").click();
    await expect(history.getByRole("table", { name: "Speichermessungen" })).toBeVisible();
    await expect(history.getByText("Nicht verfügbar", { exact: true })).toBeVisible();
    expect(await page.locator("html").evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
    await history.screenshot({ path: testInfo.outputPath("speicherverlauf.png") });
    const cleanup = page.getByRole("region", { name: "Bereinigung", exact: true });
    await cleanup.scrollIntoViewIfNeeded();
    await expect(cleanup.getByText("Bereinigungsfähiger Rückstand: 0 Datensätze.", { exact: true })).toBeVisible();
    await expect(cleanup.getByText(/Die Anzahlen sind Untergrenzen/)).toBeVisible();
    await cleanup.screenshot({ path: testInfo.outputPath("bereinigung.png") });
    await page.getByRole("heading", { name: "Datenaktualität", exact: true }).scrollIntoViewIfNeeded();
    await expect(page.getByText("Alter des letzten erfolgreichen Imports", { exact: true })).toBeVisible();
  });
}

test("Zusätzliche Messfehler lassen vorhandene Statistik und letzten Messstand sichtbar", async ({ page }) => {
  const state = operations();
  state.stale = true;
  state.unavailableReason = "Der letzte zusätzliche Messversuch ist fehlgeschlagen.";
  state.metrics = state.metrics.map((metric) => metric.id === "diskAvailableBytes" ? { ...metric, value: null, unavailableReason: "Messpfad nicht konfiguriert." } : metric);
  await page.route("**/api/statistics?**", (route) => route.fulfill({ json: { ...report, operations: state } }));
  await page.goto("/statistics");
  await expect(page.getByText("123.456", { exact: true })).toBeVisible();
  await page.getByRole("region", { name: "Betriebszustand", exact: true }).scrollIntoViewIfNeeded();
  await expect(page.getByText(/Betriebsmesswerte sind veraltet/)).toBeVisible();
  await expect(page.getByText(state.unavailableReason, { exact: true })).toBeVisible();
  await expect(page.getByText(/Messpfad nicht konfiguriert/)).toBeVisible();
  await expect(page.getByText("8 GiB", { exact: true }).first()).toBeVisible();
});
