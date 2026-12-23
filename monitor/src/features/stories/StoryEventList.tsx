import type { Ref } from "react";
import { Alert, Box, ButtonBase, Divider, Stack, Typography } from "@mui/material";
import StateMessage from "../../shared/StateMessage";
import StoryImage from "./StoryImage";
import StoryRefreshStatus from "./StoryRefreshStatus";
import { FormattedDate } from "./StoryMetadata";
import type { StoryPage } from "./storyTypes";

type Props = {
  page?: StoryPage;
  error?: string;
  isLoading: boolean;
  lastLoadedAt?: Date;
  mapFilterActive: boolean;
  onRefresh: () => void;
  onSelect: (id: string) => void;
  listRef: Ref<HTMLDivElement>;
};

export default function StoryEventList({ page, error, isLoading, lastLoadedAt, mapFilterActive, onRefresh, onSelect, listRef }: Props) {
  const stories = page?.stories ?? [];
  return <>
    <Box sx={{ px: { xs: 2, sm: 2.5 }, py: 2, flexShrink: 0 }}>
      <Stack direction="row" sx={{ justifyContent: "space-between", alignItems: "baseline", gap: 1 }}>
        <Typography variant="h3">Priorisierte Ereignisse</Typography>
        <Typography color="text.secondary" sx={{ flexShrink: 0, fontSize: "0.75rem" }}>{page ? `${stories.length} von ${page.total}` : "—"}</Typography>
      </Stack>
      <StoryRefreshStatus isLoading={isLoading} lastLoadedAt={lastLoadedAt} onRefresh={onRefresh} />
      {mapFilterActive && <Typography variant="body2" color="text.secondary">Ergebnisanzahl im aktiven Kartenausschnitt.</Typography>}
    </Box>
    <Divider />
    {error && <Alert severity="error" sx={{ m: 2 }}>Die Ereignisse konnten nicht geladen werden. {error}</Alert>}
    {page && stories.length === 0 && <StateMessage>{mapFilterActive ? "Kein Ereignis passt zu diesen Filtern im aktiven Kartenausschnitt. Mit „Zur Weltansicht“ weltweit suchen." : "Kein Ereignis passt zu diesen Filtern."}</StateMessage>}
    <Box ref={listRef} role="list" aria-label="Gefilterte Ereignisse" sx={{ minHeight: 0, "@media (min-width:800px) and (min-height:600px)": { flex: 1, overflow: "auto" } }}>
      {stories.map((story, index) => (
        <ButtonBase component="article" role="listitem" id={`story-${story.id}`} key={story.id} onClick={() => onSelect(story.id)} sx={{ display: "grid", gridTemplateColumns: { xs: "28px 56px minmax(0, 1fr)", sm: "36px 72px minmax(0, 1fr)" }, gap: { xs: 1, sm: 1.5 }, width: "100%", p: { xs: 2, sm: 2.25 }, textAlign: "left", alignItems: "start", borderBottom: 1, borderColor: "divider", overflowWrap: "anywhere", "&:hover": { bgcolor: "#f8faf9" }, "&.Mui-focusVisible": { outline: "2px solid", outlineColor: "primary.main", outlineOffset: -2 } }}>
          <Box sx={{ display: "grid", placeItems: "center", width: { xs: 28, sm: 34 }, height: 34, borderRadius: 1, bgcolor: "#eaf1ed", color: "primary.dark", fontSize: "0.75rem", fontWeight: 800 }}>{index + 1}</Box>
          <Box sx={{ overflow: "hidden", borderRadius: 1 }}><StoryImage src={story.representativeArticle.mainImageUrl} variant="thumbnail" /></Box>
          <Box sx={{ minWidth: 0 }}>
            <Typography color="primary.dark" sx={{ fontSize: "0.75rem", fontWeight: 700 }}>{story.location?.name ?? "Ohne Ortsangabe"}</Typography>
            <Typography variant="h3" sx={{ my: 0.75, fontSize: "1.05rem" }}>{story.representativeArticle.title}</Typography>
            <Typography color="text.secondary" sx={{ fontSize: "0.75rem" }}><FormattedDate value={story.effectiveTo} /> · {story.memberCount} Artikel · {story.sourceCount} {story.sourceCount === 1 ? "Domain" : "Domains"} · {story.representativeArticle.domain}</Typography>
          </Box>
        </ButtonBase>
      ))}
    </Box>
  </>;
}
