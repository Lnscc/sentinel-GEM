import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";
import StoryImage from "./StoryImage";

describe("StoryImage", () => {
  afterEach(cleanup);

  it.each([null, "", "   ", "not-a-url", "file:///story.jpg"])("zeigt für %p eine neutrale Ersatzdarstellung", (src) => {
    const { container } = render(<StoryImage src={src} variant="card" />);

    expect(container.querySelector(".story-image__placeholder")).toBeInTheDocument();
    expect(screen.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible();
    expect(container.querySelector("img")).toBeNull();
  });

  it.each(["thumbnail", "card", "detail"] as const)("behält die Ersatzdarstellung in der Variante %s bei einem Ladefehler", (variant) => {
    const { container } = render(<StoryImage src="https://images.example.com/story.jpg" variant={variant} />);
    const image = container.querySelector("img")!;

    fireEvent.error(image);

    expect(image).not.toBeVisible();
    expect(getComputedStyle(image).display).toBe("none");
    expect(container.querySelector(".story-image__placeholder")).toBeInTheDocument();
    expect(screen.queryByRole("img", { name: "Bild wird geladen" })).toBeNull();
    expect(screen.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible();
  });

  it("zeigt ein erfolgreich ladbares Bild unverändert an", () => {
    const { container } = render(<StoryImage src="https://images.example.com/story.jpg" variant="card" />);

    expect(container.querySelector("img")).toHaveAttribute("src", "https://images.example.com/story.jpg");
    expect(screen.getByRole("img", { name: "Bild wird geladen" })).toBeVisible();
    fireEvent.load(container.querySelector("img")!);
    expect(container.querySelector("img")).toBeVisible();
    expect(container.querySelector(".story-image__placeholder")).toBeNull();
  });

  it("setzt den Zustand beim Quellenwechsel zurück und ignoriert alte Bildereignisse", () => {
    const { container, rerender } = render(<StoryImage src="https://images.example.com/old.jpg" variant="card" />);
    const oldImage = container.querySelector("img")!;
    fireEvent.error(oldImage);
    rerender(<StoryImage src="https://images.example.com/new.jpg" variant="card" />);
    expect(screen.getByRole("img", { name: "Bild wird geladen" })).toBeVisible();
    const newImage = container.querySelector("img")!;
    fireEvent.load(newImage);
    fireEvent.error(oldImage);
    expect(container.querySelector(".story-image__placeholder")).toBeNull();
    expect(newImage).toBeVisible();
    rerender(<StoryImage src={null} variant="detail" />);
    expect(screen.getByRole("img", { name: "Kein Bild verfügbar" })).toBeVisible();
    expect(container.querySelector("img")).toBeNull();
  });
});
