import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ClusterMapMarker, StoryMapMarker } from "./MapMarkers";

const thumbnail = `/api/articles/42/thumbnail?v=${"a".repeat(64)}`;

describe("MapMarkers", () => {
  afterEach(cleanup);

  it.each([null, "", "   ", "not-a-url", "file:///story.jpg", "https://images.example.com/original.jpg",
    `//images.example.com${thumbnail}`, `/api/articles/0/thumbnail?v=${"a".repeat(64)}`,
    "/api/articles/42/thumbnail?v=invalid", `${thumbnail}&url=https://images.example.com/original.jpg`,
  ])("zeigt für %p einen bedienbaren Story-Fallback", (imageUrl) => {
    const onClick = vi.fn();
    const { container } = render(<StoryMapMarker title="Ereignis" imageUrl={imageUrl} selected={false} onClick={onClick} />);

    expect(container.querySelector(".live-map-marker__placeholder")).toBeInTheDocument();
    expect(container.querySelector("img")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Ereignis: Ereignis" }));
    expect(onClick).toHaveBeenCalledOnce();
  });

  it("blendet ein fehlerhaftes Bild aus, ohne die Story-Auswahl zu beeinträchtigen", () => {
    const onClick = vi.fn();
    const { container } = render(<StoryMapMarker title="Ereignis" imageUrl={thumbnail} selected={false} onClick={onClick} />);
    const image = container.querySelector("img")!;

    fireEvent.error(image);
    fireEvent.click(screen.getByRole("button", { name: "Ereignis: Ereignis" }));

    expect(image).not.toBeVisible();
    expect(container.querySelector(".live-map-marker__placeholder")).toBeInTheDocument();
    expect(onClick).toHaveBeenCalledOnce();
  });

  it("zeigt Bilder und drei bedienbare Cluster-Karten mit Fallbacks", () => {
    const onClick = vi.fn();
    const { container } = render(<ClusterMapMarker imageUrls={[thumbnail, "", null]} count="3" onClick={onClick} />);

    expect(container.querySelectorAll(".live-map-marker__image")).toHaveLength(3);
    expect(container.querySelectorAll(".live-map-marker__placeholder")).toHaveLength(3);
    expect(container.querySelector("img")).toHaveAttribute("src", thumbnail);
    fireEvent.click(screen.getByRole("button", { name: "Cluster mit 3 Ereignissen" }));
    expect(onClick).toHaveBeenCalledOnce();
  });

  it("lädt bei geänderter Bildquelle die neue Vorschau auch nach einem Bildfehler", () => {
    const props = { title: "Ereignis", selected: false, onClick: vi.fn() };
    const { container, rerender } = render(<StoryMapMarker {...props} imageUrl={thumbnail} />);
    fireEvent.error(container.querySelector("img")!);

    const updated = `/api/articles/42/thumbnail?v=${"b".repeat(64)}`;
    rerender(<StoryMapMarker {...props} imageUrl={updated} />);

    expect(container.querySelector("img")).toHaveAttribute("src", updated);
    expect(container.querySelector("img")).toBeVisible();
  });
});
