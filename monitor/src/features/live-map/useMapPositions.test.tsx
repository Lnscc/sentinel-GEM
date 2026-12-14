import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, renderHook, waitFor } from "@testing-library/react";
import { DEFAULT_FILTERS } from "../stories/StoryFilters";
import useMapPositions from "./useMapPositions";

const berlin = { id: "berlin", latitude: 52.52, longitude: 13.405 };
const paris = { id: "paris", latitude: 48.85, longitude: 2.35 };
const response = (body: unknown, ok = true) => Promise.resolve({ ok, status: ok ? 200 : 500, json: () => Promise.resolve(body) } as Response);

describe("vollständige Kartenpositionen", () => {
  beforeEach(() => vi.restoreAllMocks());
  afterEach(cleanup);

  it("zeigt Bootstrappositionen vor der API-Freigabe und lädt nach Bereitschaft genau einmal", async () => {
    let release!: (response: Response) => void;
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(() => new Promise((resolve) => { release = resolve; }));
    const { result, rerender } = renderHook(({ enabled }) => useMapPositions(DEFAULT_FILTERS, 0, enabled, [berlin]),
      { initialProps: { enabled: false } });
    expect(result.current.positions).toEqual([berlin]);
    expect(result.current.isPreview).toBe(true);
    expect(result.current.isLoading).toBe(true);
    expect(fetchMock).not.toHaveBeenCalled();
    rerender({ enabled: true });
    await waitFor(() => expect(fetchMock).toHaveBeenCalledOnce());
    rerender({ enabled: true });
    expect(fetchMock).toHaveBeenCalledOnce();
    await act(async () => { release(await response([])); });
    expect(result.current.positions).toEqual([]);
    expect(result.current.isPreview).toBe(false);
    expect(result.current.isLoading).toBe(false);
  });

  it("zeigt echte Story-Positionen während des Ladens und ersetzt sie durch die vollständige Antwort", async () => {
    let release!: (response: Response) => void;
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(() => new Promise((resolve) => { release = resolve; }));
    const { result } = renderHook(() => useMapPositions(DEFAULT_FILTERS, 0, true, [berlin, paris]));
    expect(result.current.positions).toEqual([berlin, paris]);
    expect(result.current.isPreview).toBe(true);
    expect(result.current.isLoading).toBe(true);
    await waitFor(() => expect(fetchMock).toHaveBeenCalledOnce());
    await act(async () => { release(await response([paris])); });
    expect(result.current.positions).toEqual([paris]);
    expect(result.current.isPreview).toBe(false);
    expect(result.current.isLoading).toBe(false);
  });

  it.each([false, true])("eine vollständige leere/fehlerhafte Antwort maskiert die Vorschau nicht weiter (Fehler: %s)", async (fail) => {
    let release!: (response: Response) => void;
    vi.spyOn(globalThis, "fetch").mockImplementation(() => new Promise((resolve) => { release = resolve; }));
    const { result, rerender } = renderHook(({ previews }) => useMapPositions(DEFAULT_FILTERS, 0, true, previews),
      { initialProps: { previews: [berlin] } });
    expect(result.current.isPreview).toBe(true);
    await act(async () => { release(await response([], !fail)); });
    expect(result.current.positions).toEqual([]);
    expect(result.current.isPreview).toBe(false);
    expect(result.current.isLoading).toBe(false);
    expect(Boolean(result.current.error)).toBe(fail);
    rerender({ previews: [berlin, paris] });
    expect(result.current.positions).toEqual([]);
  });

  it("verwirft alte Vollantworten auch nach dem Wechsel auf eine neue Filtervorschau", async () => {
    const pending: { signal: AbortSignal; release: (response: Response) => void }[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((_input, init) => new Promise((release) => {
      pending.push({ signal: init!.signal as AbortSignal, release });
    }));
    const { result, rerender } = renderHook(({ country, previews }) => useMapPositions({ ...DEFAULT_FILTERS, country }, 0, true, previews),
      { initialProps: { country: "GM", previews: [berlin] } });
    await waitFor(() => expect(pending).toHaveLength(1));
    rerender({ country: "FR", previews: [paris] });
    expect(result.current.positions).toEqual([paris]);
    expect(pending[0].signal.aborted).toBe(true);
    await act(async () => { pending[0].release(await response([berlin])); });
    expect(result.current.positions).toEqual([paris]);
    await act(async () => { pending[1].release(await response([])); });
    expect(result.current.positions).toEqual([]);
    expect(result.current.isPreview).toBe(false);
  });

  it("lädt alle Positionen ohne Seitenlimit und übergibt die fachlichen Filter", async () => {
    const positions = Array.from({ length: 151 }, (_, index) => ({ ...berlin, id: String(index) }));
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(() => response(positions));
    const filters = { ...DEFAULT_FILTERS, query: " Berlin ", country: "GM", hours: "6" };
    const { result, rerender } = renderHook(({ refreshKey }) => useMapPositions(filters, refreshKey), { initialProps: { refreshKey: 0 } });
    await waitFor(() => expect(result.current.positions).toHaveLength(151));
    const url = new URL(String(fetchMock.mock.calls[0][0]), "http://localhost");
    expect(url.pathname).toBe("/api/stories/map-positions");
    expect(url.searchParams.get("q")).toBe("Berlin");
    expect(url.searchParams.get("country")).toBe("GM");
    expect(url.searchParams.get("hours")).toBe("6");
    expect(url.searchParams.has("from")).toBe(false);
    expect(url.searchParams.has("bounds")).toBe(false);
    expect(url.searchParams.has("limit")).toBe(false);
    rerender({ refreshKey: 0 });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    rerender({ refreshKey: 1 });
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2));
  });

  it("verwirft eine ältere JSON-Antwort nach einem Filterwechsel", async () => {
    let releaseOld!: (value: unknown) => void;
    let oldSignal: AbortSignal | undefined;
    vi.spyOn(globalThis, "fetch").mockImplementation((input, init) => {
      if (!new URL(String(input), "http://localhost").searchParams.has("country")) {
        oldSignal = init?.signal as AbortSignal;
        return Promise.resolve({ ok: true, json: () => new Promise((resolve) => { releaseOld = resolve; }) } as Response);
      }
      return response([paris]);
    });
    const { result, rerender } = renderHook(({ country }) => useMapPositions({ ...DEFAULT_FILTERS, country }, 0), { initialProps: { country: "" } });
    await waitFor(() => expect(releaseOld).toBeDefined());
    rerender({ country: "FR" });
    await waitFor(() => expect(result.current.positions).toEqual([paris]));
    expect(oldSignal?.aborted).toBe(true);
    await act(async () => { releaseOld([berlin]); });
    expect(result.current.positions).toEqual([paris]);
  });

  it("behält Positionen bei Aktualisierungsfehlern und entfernt sie beim Filterwechsel", async () => {
    let fail = false;
    vi.spyOn(globalThis, "fetch").mockImplementation(() => fail ? response({}, false) : response([berlin]));
    const { result, rerender } = renderHook(({ country, refreshKey }) => useMapPositions({ ...DEFAULT_FILTERS, country }, refreshKey), { initialProps: { country: "", refreshKey: 0 } });
    await waitFor(() => expect(result.current.positions).toEqual([berlin]));
    fail = true;
    rerender({ country: "", refreshKey: 1 });
    await waitFor(() => expect(result.current.error).toBeTruthy());
    expect(result.current.positions).toEqual([berlin]);
    rerender({ country: "FR", refreshKey: 1 });
    await waitFor(() => expect(result.current.positions).toEqual([]));
    await waitFor(() => expect(result.current.error).toBeTruthy());
    fail = false;
    rerender({ country: "FR", refreshKey: 2 });
    await waitFor(() => expect(result.current.positions).toEqual([berlin]));
    expect(result.current.error).toBeUndefined();
  });

  it("entfernt vorherige Positionen bei einer erfolgreich leeren Antwort", async () => {
    let positions = [berlin];
    vi.spyOn(globalThis, "fetch").mockImplementation(() => response(positions));
    const { result, rerender } = renderHook(({ refreshKey }) => useMapPositions(DEFAULT_FILTERS, refreshKey), { initialProps: { refreshKey: 0 } });
    await waitFor(() => expect(result.current.positions).toEqual([berlin]));
    positions = [];
    rerender({ refreshKey: 1 });
    await waitFor(() => expect(result.current.positions).toEqual([]));
    expect(result.current.error).toBeUndefined();
  });
});
