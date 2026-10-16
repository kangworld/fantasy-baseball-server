package com.kangworld.fantasybaseball.roster.service.impl;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.common.time.FantasyTime;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.game.service.GameService;
import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerSummary;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.roster.RosterConstants;
import com.kangworld.fantasybaseball.roster.dao.RosterDao;
import com.kangworld.fantasybaseball.roster.dao.RosterPlayerDao;
import com.kangworld.fantasybaseball.roster.exception.RosterAlreadyExistsException;
import com.kangworld.fantasybaseball.roster.exception.RosterNotFoundException;
import com.kangworld.fantasybaseball.roster.exception.RosterScheduleUnavailableException;
import com.kangworld.fantasybaseball.roster.exception.RosterValidationException;
import com.kangworld.fantasybaseball.roster.exception.RosterVersionConflictException;
import com.kangworld.fantasybaseball.roster.exception.RosterWriteConflictException;
import com.kangworld.fantasybaseball.roster.model.Roster;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;
import com.kangworld.fantasybaseball.roster.service.RosterService;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class RosterServiceImpl implements RosterService {

    private static final long LOCK_LEASE_SECONDS = 3L;

    private final RosterDao rosterDao;
    private final RosterPlayerDao rosterPlayerDao;
    private final PlayerDao playerDao;
    private final KboScheduleFetchService scheduleFetchService;
    private final FantasyTime fantasyTime;
    private final GameService gameService;
    private final RedisLockManager lockManager;

    @Override
    @Transactional
    public RosterResponse submit(long memberId, RosterSubmitRequest request) {
        // 같은 회원이 명단을 동시에 제출하지 못하도록 등록 여부를 조회하기 전에 잠근다.
        lockRosterUntilCompletion(memberId);

        LocalDate rosterDate = fantasyTime.now();
        int dateId = DateIds.from(rosterDate);
        LocalDateTime now = fantasyTime.getDateTime();

        List<RosterPlayerRequest> players = request.getPlayers();

        // 이미 제출한 회원에게도 선수나 자리 중복 오류를 먼저 알린다.
        Set<Long> playerIds = validateAndCollectPlayerIds(players);

        // 이미 명단이 있으면 선수 프로필을 조회하기 전에 등록을 거절한다.
        if (rosterDao.findByMemberIdAndDateId(memberId, dateId).isPresent())
            throw new RosterAlreadyExistsException();

        // 첫 등록에는 경기일 프로필이 있는 활성 선수만 넣을 수 있다.
        List<PlayerSummary> summaries = playerDao.findSummariesByPlayerIds(dateId, playerIds);

        // 편성이 잘못됐다면 외부 경기 일정을 조회하지 않는다.
        Map<Long, PlayerSummary> playersById = validateAndIndexLineup(players, summaries);

        // 첫 등록에는 이미 경기가 시작된 팀의 선수를 넣을 수 없다.
        validateNoStartedPlayers(rosterDate, summaries);

        // 명단과 각 선수의 등록 시각은 같은 요청 시각으로 기록한다.
        Roster roster = Roster.builder()
                .memberId(memberId)
                .dateId(dateId)
                .createdAt(now)
                .updatedAt(now)
                .build();

        // 명단을 먼저 저장해야 각 배치에 같은 로스터 ID를 부여할 수 있다.
        long rosterId;
        try {
            rosterId = rosterDao.insert(roster);
        } catch (DuplicateKeyException exception) {
            // 잠금 만료 후 다른 요청이 같은 회원의 당일 명단을 먼저 저장한 경우다.
            throw new RosterAlreadyExistsException();
        }

        // 요청 순서와 관계없이 각 선수의 포지션과 순번에 맞춰 배치한다.
        List<RosterPlayer> rosterPlayers = toRosterPlayers(rosterId, players, now);

        // 선수 배치 저장이 실패하면 명단 등록도 함께 취소한다.
        rosterPlayerDao.insertAll(rosterPlayers);

        return toResponse(rosterId, roster.getVersion(), rosterDate, rosterPlayers, playersById);
    }

    @Override
    @Transactional
    public RosterResponse update(long memberId, RosterSubmitRequest request) {
        // 같은 회원의 다른 요청이 잠금을 보유 중이면 버전을 읽기 전에 거절한다.
        lockRosterUntilCompletion(memberId);

        LocalDate rosterDate = fantasyTime.now();
        int dateId = DateIds.from(rosterDate);
        LocalDateTime now = fantasyTime.getDateTime();

        List<RosterPlayerRequest> players = request.getPlayers();

        // 수정할 명단의 존재 여부나 버전보다 요청 안의 중복을 먼저 확인한다.
        Set<Long> playerIds = validateAndCollectPlayerIds(players);

        // 제출한 명단이 있어야 수정 버전을 비교할 수 있다.
        Roster roster = rosterDao.findByMemberIdAndDateId(memberId, dateId)
                .orElseThrow(RosterNotFoundException::new);

        // 구버전 클라이언트가 버전을 생략하면 방금 읽은 버전을 기준으로 삼는다.
        long expectedVersion = request.getVersion() == null ? roster.getVersion() : request.getVersion();
        if (expectedVersion != roster.getVersion())
            throw new RosterVersionConflictException();

        // 교체로 빠지는 선수까지 확인하려면 수정 전 명단이 필요하다.
        List<RosterPlayer> savedPlayers = rosterPlayerDao.findByRosterId(roster.getRosterId());

        // 등록 후 비활성화된 선수도 기존 명단의 경기 잠금 대상이다.
        List<PlayerSummary> savedSummaries = loadSavedPlayerSummaries(dateId, savedPlayers);

        // 새로 영입하는 선수에게만 현재의 활성 상태를 요구한다.
        List<PlayerSummary> summaries = loadRequestedPlayerSummaries(dateId, playerIds, savedSummaries);

        // 유지한 선수까지 포함해 전체 명단의 비용과 배치를 검사한다.
        Map<Long, PlayerSummary> playersById = validateAndIndexLineup(players, summaries);

        // 경기가 시작된 팀의 선수는 추가하거나 뺄 수 없다.
        validateStartedPlayerChange(rosterDate, savedSummaries, summaries);

        // 명단 전체를 교체하므로 기존 선수도 요청에 적힌 자리에 배치한다.
        List<RosterPlayer> rosterPlayers = toRosterPlayers(roster.getRosterId(), players, now);

        // 일정 조회 중 Redis 잠금이 만료돼도 같은 버전으로는 한 번만 교체한다.
        if (!rosterDao.advanceVersion(roster.getRosterId(), expectedVersion, now))
            throw new RosterVersionConflictException();

        // 한 자리에 두 선수를 저장할 수 없으므로 기존 배치를 먼저 지운다.
        rosterPlayerDao.deleteByRosterId(roster.getRosterId());

        // 새 배치를 저장하지 못하면 이전 배치와 버전이 함께 복구된다.
        rosterPlayerDao.insertAll(rosterPlayers);

        return toResponse(roster.getRosterId(), expectedVersion + 1, rosterDate, rosterPlayers, playersById);
    }

    @Override
    @Transactional(readOnly = true)
    public RosterResponse find(long memberId, LocalDate date) {
        int dateId = DateIds.from(date);

        // 해당 날짜에 제출한 명단이 없으면 선수 조회를 건너뛴다.
        Roster roster = rosterDao.findByMemberIdAndDateId(memberId, dateId).orElse(null);
        if (roster == null)
            return null;

        // 요청한 경기일에 저장한 배치를 기준으로 응답한다.
        List<RosterPlayer> players = rosterPlayerDao.findByRosterId(roster.getRosterId());

        // 비활성화된 선수도 해당 경기일의 프로필로 보여 준다.
        List<PlayerSummary> summaries = loadSavedPlayerSummaries(dateId, players);

        return toResponse(roster.getRosterId(), roster.getVersion(), date, players, indexByPlayerId(summaries));
    }

    @Override
    @Transactional(readOnly = true)
    public List<PlayerRecordResponse> findMyPlayerRecords(long memberId) {
        int dateId = DateIds.from(fantasyTime.now());

        return rosterDao.findByMemberIdAndDateId(memberId, dateId)
                .map(this::findRosterPlayerRecords)
                .orElse(List.of());
    }

    private List<PlayerRecordResponse> findRosterPlayerRecords(Roster roster) {
        Set<Long> playerIds = rosterPlayerDao.findByRosterId(roster.getRosterId()).stream()
                .map(RosterPlayer::getPlayerId)
                .collect(Collectors.toSet());

        return gameService.findTodayPlayerRecordsByPlayerIds(playerIds);
    }

    private void lockRosterUntilCompletion(long memberId) {
        // 등록과 수정은 같은 회원 키를 쓴다. Redis 접속 오류는 잠금 경합과 구분한다.
        RedisLock lock = lockManager.acquire("roster", LOCK_LEASE_SECONDS, memberId);
        if (lock == null)
            throw new RosterWriteConflictException();

        // 메서드가 반환된 뒤에도 커밋이나 롤백이 끝날 때까지는 잠금을 풀지 않는다.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                lockManager.release(lock);
            }
        });
    }

    private Set<Long> validateAndCollectPlayerIds(List<RosterPlayerRequest> players) {
        // 자리와 선수가 모두 겹치면 자리 중복을 먼저 알린다.
        Set<Long> playerIds = new HashSet<>();
        Map<PlayerPosition, Set<Integer>> orders = new EnumMap<>(PlayerPosition.class);
        for (RosterPlayerRequest player : players) {
            playerIds.add(player.getPlayerId());
            Set<Integer> usedOrders = orders.computeIfAbsent(player.getRosterPosition(), key -> new HashSet<>());
            if (!usedOrders.add(player.getPositionOrder()))
                throw new RosterValidationException("로스터 포지션 순서는 중복될 수 없습니다.");
        }

        if (playerIds.size() != players.size())
            throw new RosterValidationException("같은 선수는 중복 등록할 수 없습니다.");

        return playerIds;
    }

    private List<PlayerSummary> loadSavedPlayerSummaries(int dateId, List<RosterPlayer> savedPlayers) {
        Set<Long> savedIds = savedPlayers.stream().map(RosterPlayer::getPlayerId).collect(Collectors.toSet());
        List<PlayerSummary> summaries = playerDao.findSavedRosterSummaries(dateId, savedIds);

        // 프로필이 빠지면 경기가 시작된 팀의 선수를 잠금 대상에서 놓칠 수 있다.
        if (summaries.size() != savedIds.size())
            throw new RosterValidationException("저장된 로스터의 선수 정보를 확인할 수 없습니다.");

        return summaries;
    }

    private List<PlayerSummary> loadRequestedPlayerSummaries(
            int dateId, Set<Long> requestedIds, List<PlayerSummary> savedSummaries) {
        Set<Long> addedIds = new HashSet<>(requestedIds);
        List<PlayerSummary> summaries = new ArrayList<>();

        // 명단에 남는 선수는 조회한 프로필을 쓰고 신규 영입 대상에서 뺀다.
        for (PlayerSummary saved : savedSummaries) {
            if (addedIds.remove(saved.getId()))
                summaries.add(saved);
        }

        // 기존 선수가 비활성화돼도 유지할 수 있도록 신규 선수만 활성 조건으로 조회한다.
        if (!addedIds.isEmpty())
            summaries.addAll(playerDao.findSummariesByPlayerIds(dateId, addedIds));

        return summaries;
    }

    private Map<Long, PlayerSummary> validateAndIndexLineup(
            List<RosterPlayerRequest> players, List<PlayerSummary> summaries) {
        // 프로필이 없는 선수까지 포함해 비용을 계산할 수는 없다.
        if (summaries.size() != players.size())
            throw new RosterValidationException("선수 정보가 올바르지 않습니다.");

        // 경기일 기준으로 선수 비용의 합이 40을 넘으면 제출할 수 없다.
        validateTotalCost(summaries);

        // 투수는 5명, 나머지 포지션은 한 명씩 채워야 한다.
        validatePositionCounts(players);

        // 요청 순서로 선수를 찾고 저장 후 응답을 만들 때 같은 조회 결과를 쓴다.
        Map<Long, PlayerSummary> playersById = indexByPlayerId(summaries);

        // 선수별 순번과 유형, 수비 위치는 요청에 나온 순서대로 확인한다.
        validatePlayerAssignments(players, playersById);

        return playersById;
    }

    private void validateTotalCost(List<PlayerSummary> players) {
        long totalCost = players.stream()
                .mapToLong(PlayerSummary::getCost)
                .sum();

        if (totalCost > RosterConstants.COST_LIMIT)
            throw new RosterValidationException("로스터 비용 제한을 초과했습니다.");
    }

    private void validatePositionCounts(List<RosterPlayerRequest> players) {
        Map<PlayerPosition, Integer> counts = new EnumMap<>(PlayerPosition.class);
        for (RosterPlayerRequest player : players)
            counts.merge(player.getRosterPosition(), 1, Integer::sum);

        if (!counts.equals(RosterConstants.POSITION_COUNTS))
            throw new RosterValidationException("로스터 포지션 구성이 올바르지 않습니다.");
    }

    private void validatePlayerAssignments(List<RosterPlayerRequest> players, Map<Long, PlayerSummary> playersById) {
        for (RosterPlayerRequest request : players) {
            PlayerPosition position = request.getRosterPosition();
            PlayerSummary player = playersById.get(request.getPlayerId());

            // 순번이 잘못되면 해당 자리의 선수 유형보다 먼저 알린다.
            validatePositionOrder(position, request.getPositionOrder());

            // 투수 자리를 제외한 모든 자리에는 타자를 배정한다.
            validatePlayerType(position, player.getType());

            // 지명타자는 다른 수비 위치의 타자도 맡을 수 있다.
            validatePlayerPosition(position, player.getPosition());
        }
    }

    private void validatePositionOrder(PlayerPosition position, int order) {
        if (order < 1 || order > RosterConstants.POSITION_COUNTS.get(position))
            throw new RosterValidationException("로스터 포지션 순서가 올바르지 않습니다.");
    }

    private void validatePlayerType(PlayerPosition position, PlayerType type) {
        PlayerType requiredType = position == PlayerPosition.P ? PlayerType.PITCHER : PlayerType.BATTER;
        if (type != requiredType)
            throw new RosterValidationException("로스터 포지션에 등록할 수 없는 선수 유형입니다.");
    }

    private void validatePlayerPosition(PlayerPosition slot, PlayerPosition position) {
        if (slot == PlayerPosition.DH && position != PlayerPosition.P)
            return;

        if (slot != position)
            throw new RosterValidationException("로스터 포지션에 등록할 수 없는 선수 포지션입니다.");
    }

    private Map<Long, PlayerSummary> indexByPlayerId(List<PlayerSummary> players) {
        return players.stream().collect(Collectors.toMap(PlayerSummary::getId, Function.identity()));
    }

    private void validateNoStartedPlayers(LocalDate rosterDate, List<PlayerSummary> players) {
        // 첫 제출에서는 잠긴 팀의 선수가 한 명이라도 있으면 명단을 거절한다.
        Set<String> lockedTeams = findLockedTeamCodes(rosterDate);
        if (players.stream().anyMatch(player -> lockedTeams.contains(player.getTeamCode())))
            throw new RosterValidationException("이미 시작한 경기의 선수는 변경할 수 없습니다.");
    }

    private void validateStartedPlayerChange(
            LocalDate rosterDate, List<PlayerSummary> savedPlayers, List<PlayerSummary> requestedPlayers) {
        // 두 명단을 같은 시점의 일정으로 비교해야 시작 직전에도 판정이 일치한다.
        Set<String> lockedTeams = findLockedTeamCodes(rosterDate);

        // 기존 명단에서 잠긴 선수는 모두 남아야 한다.
        Set<Long> savedLockedIds = findLockedPlayerIds(savedPlayers, lockedTeams);

        // 새 명단에서 잠긴 선수 중 기존 명단에 없던 선수가 있으면 영입을 거절한다.
        Set<Long> requestedLockedIds = findLockedPlayerIds(requestedPlayers, lockedTeams);

        // 잠금 대상은 선수이므로 포지션과 순번은 비교하지 않는다.
        if (!savedLockedIds.equals(requestedLockedIds))
            throw new RosterValidationException("이미 시작한 경기의 선수는 변경할 수 없습니다.");
    }

    private Set<String> findLockedTeamCodes(LocalDate rosterDate) {
        // 화면 캐시는 갱신 중에도 이전 일정을 반환하므로 제출과 수정에는 최신 일정을 쓴다.
        List<KboScheduleGame> schedule = fetchScheduleForWrite(rosterDate);

        // 응답을 기다리는 동안 시작한 경기도 잠그도록 조회가 끝난 뒤 시각을 읽는다.
        LocalDateTime checkedAt = fantasyTime.getDateTime();

        // 더블헤더 중 한 경기라도 시작한 팀은 모든 선수를 잠근다.
        return schedule.stream()
                .filter(game -> locksRosterPlayers(game, checkedAt))
                .flatMap(game -> Stream.of(game.getHomeTeamCode(), game.getAwayTeamCode()))
                .collect(Collectors.toSet());
    }

    private List<KboScheduleGame> fetchScheduleForWrite(LocalDate rosterDate) {
        try {
            return scheduleFetchService.fetchFresh(rosterDate);
        } catch (RestClientException | IllegalStateException | DateTimeException exception) {
            throw new RosterScheduleUnavailableException(exception);
        }
    }

    private boolean locksRosterPlayers(KboScheduleGame game, LocalDateTime checkedAt) {
        KboGameStatus status = game.getStatus();

        // 경기 상태로 시작을 확인하면 예정 시각이 없거나 아직 이르더라도 잠근다.
        if (status == KboGameStatus.PLAYING || status == KboGameStatus.FINISHED || status == KboGameStatus.SUSPENDED)
            return true;

        // 취소된 경기도 시작 예정 시각부터는 잠금을 유지한다.
        LocalDateTime startAt = game.getStartAt();

        return startAt != null && !startAt.isAfter(checkedAt);
    }

    private Set<Long> findLockedPlayerIds(List<PlayerSummary> players, Set<String> lockedTeams) {
        return players.stream()
                .filter(player -> lockedTeams.contains(player.getTeamCode()))
                .map(PlayerSummary::getId)
                .collect(Collectors.toSet());
    }

    private List<RosterPlayer> toRosterPlayers(
            long rosterId,
            List<RosterPlayerRequest> players,
            LocalDateTime now) {

        return players.stream()
                .map(player -> RosterPlayer.builder()
                        .rosterId(rosterId)
                        .rosterPosition(player.getRosterPosition())
                        .positionOrder(player.getPositionOrder())
                        .playerId(player.getPlayerId())
                        .createdAt(now)
                        .updatedAt(now)
                        .build())
                .toList();
    }

    private RosterResponse toResponse(
            long rosterId,
            long version,
            LocalDate date,
            List<RosterPlayer> players,
            Map<Long, PlayerSummary> playerSummaryById) {
        List<RosterPlayerResponse> playerResponses = players.stream()
                .sorted(RosterConstants.PLAYER_ORDER)
                .map(player -> toPlayerResponse(player, playerSummaryById.get(player.getPlayerId())))
                .toList();

        return RosterResponse.builder()
                .rosterId(rosterId)
                .version(version)
                .date(date)
                .players(playerResponses)
                .build();
    }

    private RosterPlayerResponse toPlayerResponse(RosterPlayer player, PlayerSummary summary) {
        return RosterPlayerResponse.builder()
                .rosterPosition(player.getRosterPosition())
                .positionOrder(player.getPositionOrder())
                .playerId(summary.getId())
                .playerName(summary.getName())
                .playerType(summary.getType())
                .positionCode(summary.getPosition())
                .cost(summary.getCost())
                .point(summary.getPoint())
                .avgPoint(summary.getAvgPoint())
                .imgPath(summary.getImgPath())
                .build();
    }

}
