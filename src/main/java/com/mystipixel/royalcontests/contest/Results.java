package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.crop.CropType;
import com.mystipixel.royalcontests.storage.Records.Result;
import com.mystipixel.royalcontests.storage.RewardService;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Turns the final scores of a contest into placings. Holds only what never changes, so it can work on any thread.
 */
public record Results(String contestId, ContestEvent event, List<String> crops, Rules rules) {

    /** A final score. */
    public record Scored(UUID player, String name, String crop, UUID profile, long score) {
    }

    public static Results of(Contest contest) {
        return new Results(contest.id(), contest.event(), contest.crops(), contest.rules());
    }

    /** Crop by crop: the ranked players, best first, then those with points who stayed below the minimum score. */
    public List<RewardService.Placing> placings(List<Scored> scores, long finishedAt) {
        List<RewardService.Placing> out = new ArrayList<>();
        for (String crop : crops) {
            List<Scored> entries = scores.stream().filter(s -> s.crop().equals(crop)).toList();
            List<Ranking.Placed<Scored>> placed = Ranking.rank(entries, Scored::score, rules.minimumScore(), rules.brackets());
            for (Ranking.Placed<Scored> p : placed) {
                out.add(placing(p.entry(), p.position(), p.total(), p.bracket(), finishedAt));
            }
            for (Scored entry : entries) {
                if (entry.score() > 0 && entry.score() < rules.minimumScore()) {
                    out.add(placing(entry, 0, placed.size(), null, finishedAt));
                }
            }
        }
        return out;
    }

    private RewardService.Placing placing(Scored entry, int position, int total, Bracket bracket, long finishedAt) {
        return new RewardService.Placing(new Result(contestId, event.id(), entry.crop(), entry.player(), entry.name(),
                entry.score(), position, total, bracket == null ? null : bracket.id(), finishedAt),
                event.displayName(), bracket, cropName(entry.crop()), entry.profile());
    }

    /** A placing as another server stored it. */
    RewardService.Placing placing(Result result, UUID profile) {
        return new RewardService.Placing(result, event.displayName(), bracket(result.bracket()), cropName(result.crop()), profile);
    }

    private Bracket bracket(String id) {
        if (id == null) {
            return null;
        }
        return rules.brackets().stream().filter(b -> b.id().equals(id)).findFirst()
                .orElseGet(() -> new Bracket(id, id, 0, 0, List.of(), List.of()));
    }

    public String cropName(String id) {
        CropType crop = rules.crops().get(id);
        return crop == null ? id : crop.displayName();
    }
}
