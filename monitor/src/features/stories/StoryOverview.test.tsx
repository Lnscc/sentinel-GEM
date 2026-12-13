import { cleanup, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import StoryOverview from "./StoryOverview";

const mapControl = vi.hoisted(() => ({ pending: false, promise: new Promise(() => {}) }));
vi.mock("../live-map/LiveMap", () => ({ default: () => {
  if (mapControl.pending) throw mapControl.promise;
  return <div>Weltkarte</div>;
} }));
vi.mock("./StoryDetails", () => ({ default: ({ id }: { id: string }) => <article>{id}</article> }));
vi.mock("./useLagebildUrlSync", () => ({ default: () => undefined }));
vi.mock("./useStories", () => ({
  default: () => ({
    page: { stories: [], offset: 0, limit: 100, total: 0 },
    countries: [],
    error: undefined,
    isLoading: false,
    lastLoadedAt: new Date("2026-11-15T10:00:00Z"),
    refresh: () => undefined,
  }),
}));

describe("StoryOverview", () => {
  beforeEach(() => window.history.replaceState(null, "", "/?story=ukraine-story"));
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    mapControl.pending = false;
    window.history.replaceState(null, "", "/");
  });

  it("hält die Ukraine-Detailansicht innerhalb der stabilen Sidebar", () => {
    const { getByRole } = render(<StoryOverview />);
    const sidebar = getByRole("complementary", { name: "Ereignisse und Details" });
    const detailScroller = sidebar.firstElementChild;

    expect(sidebar).toHaveStyle({ minWidth: 0, overflow: "hidden" });
    expect(detailScroller).toHaveStyle({ minWidth: 0 });
    expect(detailScroller).toHaveTextContent("ukraine-story");
  });

  it("hält die Ereignisliste bedienbar, während die Karte noch geladen wird", async () => {
    window.history.replaceState(null, "", "/");
    mapControl.pending = true;
    render(<StoryOverview />);

    expect(await screen.findByText("Karte wird vorbereitet …")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Priorisierte Ereignisse" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Aktualisieren" })).toBeEnabled();
    expect(screen.getByRole("combobox", { name: "Zeitraum" })).toBeEnabled();
  });

  it.each(["Details", "Datensparen"])("startet keinen spekulativen Modulabruf bei %s", (mode) => {
    const connection = Object.getOwnPropertyDescriptor(navigator, "connection");
    if (mode === "Datensparen") {
      window.history.replaceState(null, "", "/");
      Object.defineProperty(navigator, "connection", { configurable: true, value: { saveData: true } });
    }
    const metadata = document.createElement("meta");
    metadata.name = "live-map-module";
    metadata.content = "/map-module-fixture.js";
    document.head.appendChild(metadata);
    vi.stubGlobal("requestIdleCallback", (callback: () => void) => { callback(); return 1; });
    vi.stubGlobal("cancelIdleCallback", vi.fn());
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(async () => new Response("[]"));

    try {
      render(<StoryOverview />);
      expect(fetchMock.mock.calls.map(([url]) => String(url))).not.toContain(metadata.content);
    } finally {
      metadata.remove();
      if (mode === "Datensparen") {
        if (connection) Object.defineProperty(navigator, "connection", connection);
        else Reflect.deleteProperty(navigator, "connection");
      }
    }
  });
});
