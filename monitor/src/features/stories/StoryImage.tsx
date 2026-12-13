import { Box } from "@mui/material";
import ImagePreview from "../../shared/ImagePreview";

function httpUrl(value: string | null | undefined) {
  if (!value) return undefined;

  try {
    const url = new URL(value);
    return url.protocol === "http:" || url.protocol === "https:" ? url.href : undefined;
  } catch {
    return undefined;
  }
}

export default function StoryImage({ src, variant }: { src: string | null | undefined; variant: "thumbnail" | "card" | "detail" }) {
  const url = httpUrl(src);

  return (
    <Box
      className="story-image"
      sx={{
        position: "relative",
        overflow: "hidden",
        width: "100%",
        aspectRatio: "16 / 9",
        background: "linear-gradient(135deg, #d7e4de, #a8c4b7)",
        ...(variant === "detail" ? { mt: 3, borderRadius: 1.5 } : {}),
      }}
    >
      <ImagePreview src={url} placeholderClassName="story-image__placeholder" compact={variant === "thumbnail"} lazy />
    </Box>
  );
}
