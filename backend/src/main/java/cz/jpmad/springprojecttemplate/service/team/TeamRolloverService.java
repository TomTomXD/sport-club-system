package cz.jpmad.springprojecttemplate.service.team;

import cz.jpmad.springprojecttemplate.api.ApiException;
import cz.jpmad.springprojecttemplate.api.team.dto.TeamDtos.*;
import cz.jpmad.springprojecttemplate.repository.TeamDomainRepository;
import cz.jpmad.springprojecttemplate.repository.TeamMembershipRepository;
import cz.jpmad.springprojecttemplate.service.user.ClubAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

@Service
@Transactional
@RequiredArgsConstructor
public class TeamRolloverService {
    private final ClubAccessService access;
    private final TeamDomainRepository teams;
    private final TeamMembershipRepository memberships;
    private final TeamDomainService teamService;
    private final TeamMembershipService membershipService;

    public RolloverOptions options(UUID actor, UUID sourceId, LocalDate on) {
        access.requireAdminForRead(actor);
        var source = teams.teamSeason(sourceId);
        return candidates(source, on == null ? source.endsOn().minusDays(1) : on);
    }

    public TeamSeasonResponse create(UUID actor, UUID sourceId, RolloverRequest request) {
        access.requireAdminForWrite(actor);
        var source = teams.teamSeason(sourceId);
        var eligible = candidates(source, request.sourceOn());
        var target = teams.season(request.seasonId());
        if (target.startsOn().isBefore(source.endsOn())) {
            throw ApiException.invalidField("seasonId", "Nová sezóna musí začít po skončení zdrojové sezóny.");
        }
        checkSelection(request.playerIds(), eligible.players().stream().map(RosterResponse::playerId).toList(), "playerIds");
        checkSelection(request.coachUserIds(), eligible.coaches().stream().map(CoachMembershipResponse::coachUserId).toList(), "coachUserIds");

        var created = teamService.createTeamSeason(actor,
                new TeamSeasonRequest(source.teamId(), target.id(), request.displayName()));
        for (UUID player : request.playerIds()) {
            membershipService.createPlayerMembership(actor, created.id(),
                    new PlayerMembershipRequest(player, target.startsOn(), null));
        }
        for (UUID coach : request.coachUserIds()) {
            membershipService.createCoachMembership(actor, created.id(),
                    new CoachMembershipRequest(coach, target.startsOn(), null));
        }
        return created;
    }

    private RolloverOptions candidates(TeamSeasonResponse source, LocalDate on) {
        if (!source.isClubTeam()) {
            throw ApiException.invalidField("source", "Přenést členství lze pouze u klubového týmu.");
        }
        if (on.isBefore(source.startsOn()) || !on.isBefore(source.endsOn())) {
            throw ApiException.invalidField("sourceOn", "Datum výběru musí ležet ve zdrojové sezóně.");
        }
        var players = memberships.playersOn(source.id(), on).stream()
                .map(row -> new RosterResponse(row.playerId(), row.firstName(), row.lastName(),
                        row.id(), row.validFrom(), row.validTo()))
                .toList();
        return new RolloverOptions(on, players, memberships.eligibleCoachesOn(source.id(), on));
    }

    private void checkSelection(List<UUID> selected, List<UUID> eligible, String field) {
        if (new HashSet<>(selected).size() != selected.size() || !new HashSet<>(eligible).containsAll(selected)) {
            throw ApiException.invalidField(field, "Vyberte různé osoby z aktuální nabídky pro zadané datum.");
        }
    }
}
