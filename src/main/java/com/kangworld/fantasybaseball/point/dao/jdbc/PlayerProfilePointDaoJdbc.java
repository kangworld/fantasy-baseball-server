package com.kangworld.fantasybaseball.point.dao.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.dao.projection.PlayerCostCandidate;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class PlayerProfilePointDaoJdbc implements PlayerProfilePointDao {

    private static final RowMapper<PlayerProfile> ROW_MAPPER = new PlayerProfileRowMapper();

    private final NamedParameterJdbcTemplate namedParameterJdbcTemplate;

    @Override
    public void deleteByDateId(int dateId) {
        namedParameterJdbcTemplate.update(
                "delete from player_profile where date_id = :dateId",
                new MapSqlParameterSource("dateId", dateId)
        );
    }

    @Override
    public List<PlayerProfile> findByDateId(int dateId) {
        String sql = """
                select *
                from player_profile
                where date_id = :dateId
                order by player_id asc
                """;

        return namedParameterJdbcTemplate.query(sql, new MapSqlParameterSource("dateId", dateId), ROW_MAPPER);
    }

    @Override
    public List<PlayerProfile> findByDateIds(Set<Integer> dateIds) {
        if (dateIds.isEmpty())
            return List.of();

        String sql = """
                select *
                from player_profile
                where date_id in (:dateIds)
                order by date_id asc, player_id asc
                """;

        return namedParameterJdbcTemplate.query(
                sql,
                new MapSqlParameterSource("dateIds", dateIds),
                ROW_MAPPER);
    }

    @Override
    public List<PlayerCostCandidate> findCostCandidates(int fromDateId, int targetDateId) {
        // 기간 내 기록이 없는 선수도 남기기 위해 점수 집계 기간은 조인 조건에 둔다.
        String sql = """
                select pp.player_id, p.player_type, sum(dp.point) as total_point
                from player_profile pp
                join player p on p.player_id = pp.player_id
                left join player_daily_point dp on dp.player_id = pp.player_id
                    and dp.date_id between :fromDateId and :targetDateId
                where pp.date_id = :targetDateId
                  and p.status = :status
                group by pp.player_id, p.player_type
                """;
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("fromDateId", fromDateId)
                .addValue("targetDateId", targetDateId)
                .addValue("status", PlayerStatus.ACTIVE.name());

        // 기록이 없는 선수의 합계를 0점으로 바꾸면 순위에 잘못 포함된다.
        return namedParameterJdbcTemplate.query(sql, parameters, (rs, rowNum) -> new PlayerCostCandidate(
                rs.getLong("player_id"),
                PlayerType.valueOf(rs.getString("player_type")),
                rs.getObject("total_point", Integer.class)));
    }

    @Override
    public void insertAll(List<PlayerProfile> profiles) {
        if (profiles.isEmpty())
            return;

        String sql = """
                insert into player_profile values (
                    :dateId,
                    :playerId,
                    :cost,
                    :point,
                    :avgPoint,
                    :pointGameCount,
                    :createdAt,
                    :updatedAt
                )
                """;

        MapSqlParameterSource[] parameters = profiles.stream()
                .map(this::toParameterSource)
                .toArray(MapSqlParameterSource[]::new);

        namedParameterJdbcTemplate.batchUpdate(sql, parameters);
    }

    @Override
    public void updateCostAll(int dateId, Map<Long, Integer> costByPlayerId) {
        if (costByPlayerId.isEmpty())
            return;

        String sql = """
                update player_profile
                set cost = :cost
                where date_id = :dateId
                  and player_id = :playerId
                """;

        MapSqlParameterSource[] parameters = costByPlayerId.entrySet().stream()
                .map(entry -> new MapSqlParameterSource()
                        .addValue("dateId", dateId)
                        .addValue("playerId", entry.getKey())
                        .addValue("cost", entry.getValue()))
                .toArray(MapSqlParameterSource[]::new);

        namedParameterJdbcTemplate.batchUpdate(sql, parameters);
    }

    private MapSqlParameterSource toParameterSource(PlayerProfile profile) {
        return new MapSqlParameterSource()
                .addValue("dateId", profile.getDateId())
                .addValue("playerId", profile.getPlayerId())
                .addValue("cost", profile.getCost())
                .addValue("point", profile.getPoint())
                .addValue("avgPoint", profile.getAvgPoint())
                .addValue("pointGameCount", profile.getPointGameCount())
                .addValue("createdAt", Timestamp.valueOf(profile.getCreatedAt()))
                .addValue("updatedAt", Timestamp.valueOf(profile.getUpdatedAt()));
    }

    private static class PlayerProfileRowMapper implements RowMapper<PlayerProfile> {

        @Override
        public PlayerProfile mapRow(ResultSet rs, int rowNum) throws SQLException {
            return PlayerProfile.builder()
                    .dateId(rs.getInt("date_id"))
                    .playerId(rs.getLong("player_id"))
                    .cost(rs.getInt("cost"))
                    .point(rs.getInt("point"))
                    .avgPoint(rs.getInt("avg_point"))
                    .pointGameCount(rs.getInt("point_game_count"))
                    .createdAt(rs.getTimestamp("created_at").toLocalDateTime())
                    .updatedAt(rs.getTimestamp("updated_at").toLocalDateTime())
                    .build();
        }

    }

}
