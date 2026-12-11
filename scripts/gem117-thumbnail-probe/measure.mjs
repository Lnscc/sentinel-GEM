import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { readFile, mkdir, writeFile } from "node:fs/promises";
import path from "node:path";
import { promisify } from "node:util";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const corpus = path.resolve(root, process.argv[2] ?? "target/gem-thumbnail-probe");
const output = path.resolve(root, process.argv[3] ?? "target/gem117-thumbnail-probe");
const java = process.env.JAVA ?? (process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, "bin/java") : "java");
const require = createRequire(path.join(root, "monitor/package.json"));
const { chromium } = require("playwright");
const manifest = JSON.parse(await readFile(path.join(corpus, "manifest.json"), "utf8"));
const dependencies = (await readFile(path.join(root, "engine/target/thumbnail-classpath.txt"), "utf8")).trim();
await mkdir(output, { recursive: true });
const { stdout } = await promisify(execFile)(java, ["--class-path", `${path.join(root, "engine/target/classes")}${path.delimiter}${dependencies}`,
  path.join(root, "scripts/gem117-thumbnail-probe/ThumbnailProbe.java"), path.join(corpus, "originals"),
  path.join(output, "thumbnails")], { windowsHide: true, maxBuffer: 1024 * 1024 });
const rows = stdout.trim().split(/\r?\n/).map(line => {
  const [filename, status, originalBytes, thumbnailBytes, firstNs, repeatedMedianNs, width, height, result] = line.split("\t");
  const original = manifest.images.find(image => image.filename === filename);
  return { filename, status, originalBytes: +originalBytes, thumbnailBytes: +thumbnailBytes,
    firstRenderMs: +firstNs / 1e6, repeatedRenderMedianMs: +repeatedMedianNs / 1e6,
    width: +width, height: +height, ...(status === "ok" ? { thumbnail: result } : { error: result }),
    url: original?.url, domain: original?.domain, originalType: original?.type };
});
const supported = rows.filter(row => row.status === "ok");
if (!supported.length) throw new Error("No renderable source images; no delivery comparison possible");
await writeFile(path.join(output, "render-results.json"), JSON.stringify(rows, null, 2));
const contentTypes = { jpg: "image/jpeg", png: "image/png", webp: "image/webp", avif: "image/avif" };
const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, "http://localhost");
    const row = rows.find(candidate => candidate.filename === url.searchParams.get("file"));
    if (!row || !["/original", "/thumbnail"].includes(url.pathname)) { res.writeHead(404).end(); return; }
    const isOriginal = url.pathname === "/original";
    if (!isOriginal && row.status !== "ok") { res.writeHead(404).end(); return; }
    const filename = isOriginal ? path.join(corpus, "originals", row.filename) : path.join(output, "thumbnails", row.thumbnail);
    const data = await readFile(filename);
    res.writeHead(200, { "Content-Type": isOriginal ? contentTypes[row.filename.split(".").at(-1)] : "image/jpeg",
      "Content-Length": data.length, "Cache-Control": "no-store" });
    res.end(data);
  } catch { res.writeHead(500).end(); }
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const baseUrl = `http://127.0.0.1:${server.address().port}`;
const style = `<style>body{font:14px Arial;background:#eff4f1;color:#183d32;margin:24px}.row{display:flex;align-items:center;gap:26px;margin:12px 0}.card{width:76px;height:44px;border:3px solid white;border-radius:13px;overflow:hidden;background:linear-gradient(135deg,#d7e4de,#a8c4b7);box-shadow:0 5px 14px #0b473433;flex-shrink:0}.card img{width:100%;height:100%;object-fit:cover}.label{width:340px}.fallback{display:grid;place-items:center;height:100%;color:#fff;font-size:22px}</style>`;
const image = (row, variant) => `<span class="card">${variant === "thumbnail" && row.status !== "ok"
  ? '<span class="fallback">▧</span>' : `<img src="${baseUrl}/${variant}?file=${encodeURIComponent(row.filename)}">`}</span>`;
const compareHtml = `${style}<h1>GEM-117: unveränderte Originale und Produktionsvorschauen</h1><p>Links Original · rechts JPEG oder Platzhalter · tatsächliche Bildfläche 76 × 44 CSS-Pixel</p>${rows.map(row => `<div class="row"><span class="label">${row.filename} · ${row.domain}<br>${row.status === "ok" ? `${row.originalBytes.toLocaleString("de-DE")} → ${row.thumbnailBytes.toLocaleString("de-DE")} Bytes` : `Platzhalter: ${row.error}`}</span>${image(row, "original")}${image(row, "thumbnail")}</div>`).join("")}`;
const relativeHref = filename => path.relative(output, filename).split(path.sep).map(encodeURIComponent).join("/");
const offlineHtml = rows.reduce((html, row) => html
  .replaceAll(`${baseUrl}/original?file=${encodeURIComponent(row.filename)}`,
    relativeHref(path.join(corpus, "originals", row.filename)))
  .replaceAll(`${baseUrl}/thumbnail?file=${encodeURIComponent(row.filename)}`,
    relativeHref(path.join(output, "thumbnails", row.thumbnail ?? "missing"))), compareHtml);
await writeFile(path.join(output, "comparison.html"), offlineHtml);
const browser = await chromium.launch({ headless: true, executablePath: process.env.CHROMIUM });
const measurements = [];
try {
  for (const dpr of [1, 2]) {
    const context = await browser.newContext({ viewport: { width: 1000, height: 900 }, deviceScaleFactor: dpr });
    const page = await context.newPage();
    await page.setContent(compareHtml);
    await page.evaluate(() => Promise.all([...document.images].map(image => image.decode())));
    await page.screenshot({ path: path.join(output, `comparison-dpr${dpr}.png`), fullPage: true });
    await context.close();
  }
  // Use exactly the same successfully rendered sources and 36 repeated image elements in both variants.
  const elements = Array.from({ length: 36 }, (_, i) => supported[i % supported.length]);
  for (const profile of ["local", "4mbit-40ms"]) {
    for (let repetition = 0; repetition < 5; repetition++) {
      for (const variant of repetition % 2 ? ["thumbnail", "original"] : ["original", "thumbnail"]) {
        const context = await browser.newContext({ viewport: { width: 1000, height: 900 }, deviceScaleFactor: 2 });
        const page = await context.newPage();
        const cdp = await context.newCDPSession(page);
        await cdp.send("Network.enable");
        await cdp.send("Network.setCacheDisabled", { cacheDisabled: true });
        if (profile !== "local") await cdp.send("Network.emulateNetworkConditions", {
          offline: false, latency: 40, downloadThroughput: 500000, uploadThroughput: 500000,
        });
        let transferredBytes = 0;
        let requests = 0;
        cdp.on("Network.loadingFinished", event => { transferredBytes += event.encodedDataLength; requests++; });
        await page.setContent(`${style}<div id="images"></div>`);
        const markup = elements.map(row => image(row, variant)).join("");
        const elapsedMs = await page.evaluate(async html => {
          const started = performance.now();
          document.querySelector("#images").innerHTML = html;
          await Promise.all([...document.images].map(image => image.decode()));
          await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
          return performance.now() - started;
        }, markup);
        measurements.push({ profile, repetition, variant, elapsedMs, transferredBytes, requests });
        await context.close();
      }
    }
  }
} finally {
  await browser.close();
  await new Promise(resolve => server.close(resolve));
}
const median = values => values.toSorted((a, b) => a - b)[Math.floor(values.length / 2)];
const sum = (items, key) => items.reduce((total, row) => total + row[key], 0);
const summary = {
  measuredAt: new Date().toISOString(), corpusImages: rows.length, renderedImages: supported.length,
  nodeVersion: process.version,
  rendererClassSha256: createHash("sha256").update(await readFile(path.join(root,
    "engine/target/classes/com/example/globalnewsenginev1/images/ThumbnailRenderer.class"))).digest("hex"),
  fallbackImages: rows.length - supported.length, supportedOriginalBytes: sum(supported, "originalBytes"),
  thumbnailBytes: sum(supported, "thumbnailBytes"), averageThumbnailBytes: sum(supported, "thumbnailBytes") / supported.length,
  medianFirstRenderMs: median(supported.map(row => row.firstRenderMs)),
  medianRepeatedRenderMs: median(supported.map(row => row.repeatedRenderMedianMs)),
  perProfile: ["local", "4mbit-40ms"].map(profile => ({ profile,
    variants: ["original", "thumbnail"].map(variant => {
      const selected = measurements.filter(row => row.profile === profile && row.variant === variant);
      return { variant, medianMs: median(selected.map(row => row.elapsedMs)),
        minMs: Math.min(...selected.map(row => row.elapsedMs)), maxMs: Math.max(...selected.map(row => row.elapsedMs)),
        medianHttpBytes: median(selected.map(row => row.transferredBytes)),
        requests: [...new Set(selected.map(row => row.requests))] };
    }) })),
};
await writeFile(path.join(output, "measurements.json"), JSON.stringify(measurements, null, 2));
await writeFile(path.join(output, "summary.json"), JSON.stringify(summary, null, 2));
console.log(JSON.stringify(summary, null, 2));
