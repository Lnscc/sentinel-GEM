import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ClusterMapMarker, StoryMapMarker } from "./MapMarkers";

const thumbnail = `/api/articles/42/thumbnail?v=${"a".repeat(64)}`;

describe("MapMarkers", () => {
  beforeEach(() => {
    vi.stubGlobal("IntersectionObserver", class {
      constructor(private callback: IntersectionObserverCallback) {}
      observe(target: Element) { this.callback([{ target, isIntersecting: true } as IntersectionObserverEntry], this as unknown as IntersectionObserver); }
      disconnect() {}
    });
    vi.stubGlobal("URL", class extends URL {
      static createObjectURL = vi.fn(() => "blob:thumbnail-" + Math.random());
      static revokeObjectURL = vi.fn();
    });
    vi.spyOn(globalThis, "fetch").mockImplementation(() => Promise.resolve(new Response(new Uint8Array([1]))));
  });
  afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it.each([null, "", "   ", "not-a-url", "file:///story.jpg", "https://images.example.com/original.jpg",
    `//images.example.com${thumbnail}`, `/api/articles/0/thumbnail?v=${"a".repeat(64)}`,
    "/api/articles/42/thumbnail?v=invalid", `${thumbnail}&url=https://images.example.com/original.jpg`,
  ])("zeigt für %p einen bedienbaren Story-Fallback", (imageUrl) => {
    const onClick = vi.fn();
    const { container } = render(<StoryMapMarker title="Ereignis" imageUrl={imageUrl} selected={false} onClick={onClick} />);

    expect(container.querySelector(".live-map-marker__placeholder")).toBeInTheDocument();
    expect(screen.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible();
    expect(container.querySelector("img")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Ereignis: Ereignis" }));
    expect(onClick).toHaveBeenCalledOnce();
  });

  it("blendet ein fehlerhaftes Bild aus, ohne die Story-Auswahl zu beeinträchtigen", async () => {
    const onClick = vi.fn();
    const { container } = render(<StoryMapMarker title="Ereignis" imageUrl={thumbnail} selected={false} onClick={onClick} />);
    await waitFor(() => expect(container.querySelector("img")).not.toBeNull());
    const image = container.querySelector("img")!;

    fireEvent.error(image);
    fireEvent.click(screen.getByRole("button", { name: "Ereignis: Ereignis" }));

    expect(image).not.toBeVisible();
    expect(container.querySelector(".live-map-marker__placeholder")).toBeInTheDocument();
    expect(screen.queryByRole("img", { name: "Bild wird geladen" })).toBeNull();
    expect(onClick).toHaveBeenCalledOnce();
  });

  it("zeigt Bilder und drei bedienbare Cluster-Karten mit Fallbacks", async () => {
    const onClick = vi.fn();
    const { container } = render(<ClusterMapMarker imageUrls={[thumbnail, "", null]} count="3" onClick={onClick} />);

    expect(container.querySelectorAll(".live-map-marker__image")).toHaveLength(3);
    expect(container.querySelectorAll(".live-map-marker__placeholder")).toHaveLength(3);
    await waitFor(() => expect(container.querySelector("img")).toHaveAttribute("data-source", thumbnail));
    fireEvent.click(screen.getByRole("button", { name: "Cluster mit 3 Ereignissen" }));
    expect(onClick).toHaveBeenCalledOnce();
  });

  it("lädt bei geänderter Bildquelle die neue Vorschau auch nach einem Bildfehler", async () => {
    const props = { title: "Ereignis", selected: false, onClick: vi.fn() };
    const { container, rerender } = render(<StoryMapMarker {...props} imageUrl={thumbnail} />);
    await waitFor(() => expect(container.querySelector("img")).not.toBeNull());
    fireEvent.error(container.querySelector("img")!);

    const updated = `/api/articles/42/thumbnail?v=${"b".repeat(64)}`;
    rerender(<StoryMapMarker {...props} imageUrl={updated} />);

    await waitFor(() => expect(container.querySelector("img")).toHaveAttribute("data-source", updated));
    expect(screen.getByRole("img", { name: "Bild wird geladen" })).toBeVisible();
    fireEvent.load(container.querySelector("img")!);
    expect(container.querySelector("img")).toBeVisible();
    expect(container.querySelector(".live-map-marker__placeholder")).toBeNull();
  });

  it("lädt zuerst eine Cluster-Vorschau und ergänzt danach die beiden übrigen Karten", async () => {
    let release!: (response: Response) => void;
    vi.mocked(fetch).mockImplementationOnce(() => new Promise((resolve) => { release = resolve; }));
    const urls = [thumbnail, thumbnail.replace("/42/", "/43/"), thumbnail.replace("/42/", "/44/")];
    const { container } = render(<ClusterMapMarker imageUrls={urls} count="3" onClick={vi.fn()} />);
    await waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
    expect(vi.mocked(fetch).mock.calls[0][0]).toBe(thumbnail);
    expect(container.querySelectorAll(".live-map-marker__image")).toHaveLength(3);
    expect(screen.getAllByRole("img", { name: "Bild wird geladen" })).toHaveLength(3);
    await act(async () => { release(new Response(new Uint8Array([1]))); });
    await waitFor(() => expect(container.querySelectorAll("img")).toHaveLength(3));
    expect(fetch).toHaveBeenCalledTimes(3);
  });

  it("beendet die Ladeanzeige auch bei einem HTTP-Fehler der Vorschau", async () => {
    vi.mocked(fetch).mockResolvedValueOnce(new Response(null, { status: 502 }));
    const { container } = render(<StoryMapMarker title="Ohne Vorschau" imageUrl={thumbnail} selected={false} onClick={vi.fn()} />);
    await waitFor(() => expect(screen.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible());
    expect(screen.queryByRole("img", { name: "Bild wird geladen" })).toBeNull();
    expect(container.querySelector("img")).toBeNull();
  });

  it("bricht einen unsichtbar gewordenen Bildabruf ab und ignoriert seine späte Antwort", async () => {
    let visibility!: IntersectionObserverCallback;
    let target!: Element;
    vi.stubGlobal("IntersectionObserver", class {
      constructor(callback: IntersectionObserverCallback) { visibility = callback; }
      observe(element: Element) { target = element; }
      disconnect() {}
    });
    let release!: (response: Response) => void;
    vi.mocked(fetch).mockImplementation(() => new Promise((resolve) => { release = resolve; }));
    const { container } = render(<StoryMapMarker title="Ereignis" imageUrl={thumbnail} selected={false} onClick={vi.fn()} />);
    expect(fetch).not.toHaveBeenCalled();
    act(() => visibility([{ target, isIntersecting: true } as IntersectionObserverEntry], {} as IntersectionObserver));
    await waitFor(() => expect(fetch).toHaveBeenCalledOnce());
    const signal = vi.mocked(fetch).mock.calls[0][1]!.signal;
    act(() => visibility([{ target, isIntersecting: false } as IntersectionObserverEntry], {} as IntersectionObserver));
    expect(signal!.aborted).toBe(true);
    await act(async () => { release(new Response(new Uint8Array([1]))); });
    expect(container.querySelector("img")).toBeNull();
  });
});
