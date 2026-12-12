import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import createMapImageLoader from "./mapImageLoader";

describe("priorisierte Kartenbilder", () => {
  beforeEach(() => vi.stubGlobal("URL", class extends URL {
    static createObjectURL = vi.fn(() => "blob:preview");
    static revokeObjectURL = vi.fn();
  }));
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it("begrenzt gleichzeitige Abrufe und zieht weitere erste Vorschauen vor Zusatzbildern vor", async () => {
    const releases: ((response: Response) => void)[] = [];
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(() => new Promise((resolve) => releases.push(resolve)));
    const loader = createMapImageLoader(1);
    const done = vi.fn();
    const cancel = [loader.subscribe("/first", 0, done), loader.subscribe("/extra", 1, done), loader.subscribe("/next-first", 0, done)];
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual(["/first"]);
    releases[0](new Response(new Uint8Array([1])));
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toEqual(["/first", "/next-first"]));
    releases[1](new Response(new Uint8Array([1])));
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toEqual(["/first", "/next-first", "/extra"]));
    cancel.forEach((unsubscribe) => unsubscribe());
  });

  it("teilt gleiche Quellen und gibt beim letzten Abbruch den Slot sofort frei", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(() => new Promise(() => {}));
    const loader = createMapImageLoader(1);
    const one = loader.subscribe("/shared", 0, vi.fn());
    const two = loader.subscribe("/shared", 0, vi.fn());
    const next = loader.subscribe("/next", 0, vi.fn());
    expect(fetchMock).toHaveBeenCalledOnce();
    one();
    expect(fetchMock.mock.calls[0][1]!.signal!.aborted).toBe(false);
    two();
    expect(fetchMock.mock.calls[0][1]!.signal!.aborted).toBe(true);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    next();
  });
});
