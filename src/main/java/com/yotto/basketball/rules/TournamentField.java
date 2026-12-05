package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Round;

import java.util.List;
import java.util.Map;

/**
 * One season's completed NCAA tournament from the Round of 64 on, as plain
 * data: the teams, every game with its actual winner, and the bracket tree
 * (each later game points at the two games that fed it). First Four games are
 * not part of the field — the Round of 64 starts from the teams that actually
 * played in it.
 *
 * @param games bracket order: Round of 64 first, championship last; a game's
 *              {@code index} is its position in this list
 */
public record TournamentField(int year, List<TGame> games, Map<Long, TeamRef> teams) {

    public record TeamRef(long id, String name, String abbr, String logoUrl, int seed) {}

    /**
     * @param feedA    index of the game whose winner is {@code teamA} (-1 in the Round of 64)
     * @param walkover a game decided without being played (2021 Oregon–VCU): never scored
     */
    public record TGame(int index, Round round, String region, long teamA, long teamB,
                        long winner, Integer scoreA, Integer scoreB, boolean walkover,
                        int feedA, int feedB) {}

    public TGame championship() { return games.get(games.size() - 1); }
}
