import { act, cleanup, renderHook, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import useStories from "./useStories";

const filters = { query: "", hours: "24", country: "" };
const page = { stories: [], offset: 0, limit: 100, total: 0 };

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it("trennt Filterwechsel, verspätete Antworten und Refresh-Fehler", async () => {
  let finish!: (value: Response) => void;
  const pending = new Promise<Response>((resolve) => { finish = resolve; });
  const fetchMock = vi.fn()
    .mockResolvedValueOnce(Response.json(page))
    .mockReturnValueOnce(pending)
    .mockResolvedValueOnce(Response.json({ ...page, total: 3 }))
    .mockResolvedValueOnce(new Response(null, { status: 500 }))
    .mockResolvedValueOnce(new Response(null, { status: 503 }));
  vi.stubGlobal("fetch", fetchMock);
  const { result, rerender } = renderHook((hours: string) => useStories({ ...filters, hours }), { initialProps: "24" });
  await waitFor(() => expect(result.current.page).toEqual(page));
  expect(fetchMock.mock.calls[0][0]).toBe("/api/stories?offset=0&limit=100&sort=priority&direction=desc&hours=24");
  rerender("12");
  expect(result.current.page).toBeUndefined();
  rerender("6");
  await waitFor(() => expect(result.current.page?.total).toBe(3));
  await act(async () => { finish(Response.json(page)); });
  expect(result.current.page?.total).toBe(3);
  act(() => result.current.refresh());
  await waitFor(() => expect(result.current.error).toBe("HTTP 500"));
  expect(result.current.page?.total).toBe(3);
  rerender("12");
  await waitFor(() => expect(result.current.error).toBe("HTTP 503"));
  expect(result.current.page).toBeUndefined();
});

it("gibt die Bandbreite bei Antwortheadern vor dem noch ausstehenden Listeninhalt frei", async () => {
  let releaseBody!: (value: typeof page) => void;
  const body = new Promise<typeof page>((resolve) => { releaseBody = resolve; });
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue({ ok: true, json: () => body }));
  const headers = vi.fn();
  const { result } = renderHook(() => useStories(filters, undefined, headers));

  await waitFor(() => expect(headers).toHaveBeenCalledOnce());
  expect(result.current.page).toBeUndefined();
  expect(result.current.isLoading).toBe(true);
  await act(async () => { releaseBody(page); });
  await waitFor(() => expect(result.current.page).toEqual(page));
});

it("ignoriert verspätete Header eines bereits abgebrochenen Listenabrufs", async () => {
  let releaseHeaders!: (value: Response) => void;
  const response = new Promise<Response>((resolve) => { releaseHeaders = resolve; });
  const fetchMock = vi.fn().mockReturnValue(response);
  vi.stubGlobal("fetch", fetchMock);
  const headers = vi.fn();
  const { unmount } = renderHook(() => useStories(filters, undefined, headers));
  const signal = fetchMock.mock.calls[0][1].signal as AbortSignal;
  unmount();
  expect(signal.aborted).toBe(true);

  await act(async () => { releaseHeaders(new Response(JSON.stringify(page))); });
  expect(headers).not.toHaveBeenCalled();
});
