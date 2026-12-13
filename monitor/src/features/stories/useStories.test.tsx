import { act, cleanup, renderHook, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import useStories from "./useStories";

const filters = { query: "", hours: "24", country: "" };
const page = { stories: [], offset: 0, limit: 100, total: 0 };

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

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
