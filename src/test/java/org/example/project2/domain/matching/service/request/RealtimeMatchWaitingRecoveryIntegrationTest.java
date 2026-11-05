package org.example.project2.domain.matching.service.request;

import org.example.project2.domain.matching.entity.MatchRequest;
import org.example.project2.domain.matching.entity.MatchRequestStatus;
import org.example.project2.domain.matching.repository.MatchRequestRepository;
import org.example.project2.domain.matching.repository.RealtimeMatchWaitingStore;
import org.example.project2.domain.personality.entity.PersonalityTag;
import org.example.project2.domain.user.entity.User;
import org.example.project2.domain.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 실제 장애 주입은 performance/run-reliability.ps1의 격리된 컨테이너에서만 허용합니다. */
@SpringBootTest(properties = {
        "app.matching.waiting-reconcile-initial-delay=1h",
        "app.matching.proposal-search-initial-delay=1h",
        "app.matching.proposal-reconcile-initial-delay=1h"
})
@EnabledIfEnvironmentVariable(named = "MATCHING_RELIABILITY_TEST", matches = "true")
class RealtimeMatchWaitingRecoveryIntegrationTest {
    private static final int REQUEST_COUNT = 205;
    private static final String CONTAINER = "project2-reliability-valkey";
    private static final String GEO_KEY = "match:waiting:geo";
    private static final GeometryFactory GEOMETRY = new GeometryFactory(new PrecisionModel(), 4326);

    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired UserRepository users;
    @Autowired MatchRequestRepository requests;
    @Autowired RealtimeMatchWaitingStore waitingStore;
    @Autowired RealtimeMatchWaitingReconciliationService reconciliation;
    @Autowired RealtimeMatchWaitingRepairService repairService;
    @Autowired TransactionTemplate transactions;

    private final List<Fixture> waiting = new ArrayList<>();
    private final List<Fixture> controls = new ArrayList<>();
    private final Map<Long, Instant> controlUpdatedAt = new HashMap<>();
    private boolean isolatedEnvironmentVerified;

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = dataSource.getConnection()) {
            assertThat(connection.getMetaData().getURL()).startsWith(
                    "jdbc:postgresql://127.0.0.1:5434/project2_loadtest?");
            assertThat(connection.getSchema()).isEqualTo("reliability");
        }
        var connectionFactory = (LettuceConnectionFactory) redis.getConnectionFactory();
        assertThat(connectionFactory.getHostName()).isEqualTo("127.0.0.1");
        assertThat(connectionFactory.getPort()).isEqualTo(6381);
        assertThat(connectionFactory.getDatabase()).isZero();
        assertThat(connectionFactory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(200));
        assertThat(docker("inspect", "--format", "{{.Config.Image}}", CONTAINER))
                .isEqualTo("valkey/valkey:8.1.9-alpine");
        assertThat(docker("inspect", "--format", "{{json .Config.Labels}}", CONTAINER))
                .contains("\"com.docker.compose.project\":\"project2-reliability\"");
        assertThat(requests.count()).as("측정 시작 시 테스트 스키마는 비어 있어야 합니다").isZero();
        isolatedEnvironmentVerified = true;
        transactions.executeWithoutResult(status -> {
            for (int i = 0; i < REQUEST_COUNT; i++) {
                waiting.add(createFixture(MatchRequestStatus.WAITING));
            }
            for (MatchRequestStatus state : List.of(MatchRequestStatus.CONFIRMING,
                    MatchRequestStatus.MATCHED, MatchRequestStatus.CANCELLED, MatchRequestStatus.EXPIRED)) {
                controls.add(createFixture(state));
            }
        });
        controls.forEach(fixture -> controlUpdatedAt.put(fixture.id(), updatedAt(fixture)));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (!isolatedEnvironmentVerified) {
            return;
        }
        if (!"true".equals(docker("inspect", "--format", "{{.State.Running}}", CONTAINER))) {
            restartValkey();
        }
        for (Fixture fixture : allFixtures()) {
            waitingStore.remove(fixture.userId(), fixture.id());
        }
        transactions.executeWithoutResult(status -> {
            requests.deleteAllById(allFixtures().stream().map(Fixture::id).toList());
            requests.flush();
            users.deleteAllById(allFixtures().stream().map(Fixture::userId).toList());
            users.flush();
        });
    }

    @Test
    void restoresDeletedWaitingKeysAcrossThreeBatches() {
        activateAll(Duration.ofMinutes(5));
        redis.delete(waiting.stream().map(fixture -> requestKey(fixture.id())).toList());
        assertThat(waiting.stream().filter(this::hasCompleteEntry)).isEmpty();

        long started = System.nanoTime();
        List<Integer> batches = reconcileThreeBatches();
        long elapsed = elapsedMillis(started);
        verifyResult("deleted_keys", Set.of(), batches, elapsed);
        assertThat(batches).containsExactly(100, 100, 5);
        assertThat(reconcileThreeBatches()).containsOnly(0);
    }

    @Test
    void expiresRequestsAfterActualValkeyTtlAndDbWaitingTimeHaveElapsed() throws Exception {
        ageRequests(waiting);
        activateAll(Duration.ofSeconds(2));
        awaitWaitingKeysExpired();
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isEqualTo((long) REQUEST_COUNT);

        long started = System.nanoTime();
        List<Integer> batches = reconcileThreeBatches();
        long elapsed = elapsedMillis(started);
        verifyResult("expired_ttl", waitingIds(), batches, elapsed);
        assertThat(batches).containsExactly(100, 100, 5);
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isZero();
        assertThat(reconcileThreeBatches()).containsOnly(0);
    }

    @Test
    void preservesDbDuringOutageAndRecoversAfterValkeyRestart() throws Exception {
        Set<Long> expiredIds = new HashSet<>();
        List<Fixture> aged = waiting.subList(0, 103);
        ageRequests(aged);
        aged.forEach(fixture -> expiredIds.add(fixture.id()));
        activateAll(Duration.ofMinutes(5));
        Map<Long, Instant> beforeOutage = new HashMap<>();
        waiting.forEach(fixture -> beforeOutage.put(fixture.id(), updatedAt(fixture)));
        docker("stop", "--time", "1", CONTAINER);
        try {
            long started = System.nanoTime();
            assertThat(repairService.repair(waiting.get(0).id()))
                    .isEqualTo(RealtimeMatchWaitingReconciliationService.RepairResult.REDIS_UNAVAILABLE);
            List<Integer> batches = reconcileThreeBatches();
            long elapsed = elapsedMillis(started);
            long changed = waiting.stream().filter(fixture -> status(fixture) != MatchRequestStatus.WAITING
                    || !updatedAt(fixture).equals(beforeOutage.get(fixture.id()))).count();
            System.out.printf("RECOVERY_RESULT scenario=valkey_down requests=%d restored=0 expired=0 "
                            + "unprocessed=%d wrongStateChanges=%d repaired=%d elapsedMs=%d%n",
                    REQUEST_COUNT, REQUEST_COUNT, changed, batches.stream().mapToInt(Integer::intValue).sum(), elapsed);
            assertThat(batches).containsOnly(0);
            assertThat(changed).as("장애 중 DB 상태나 대기 시작 시각을 바꾸면 안 됩니다").isZero();
        } finally {
            restartValkey();
        }

        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isZero();
        long started = System.nanoTime();
        List<Integer> batches = reconcileThreeBatches();
        long elapsed = elapsedMillis(started);
        verifyResult("valkey_restarted", expiredIds, batches, elapsed);
        assertThat(batches).containsExactly(100, 100, 5);
        assertThat(reconcileThreeBatches()).containsOnly(0);
    }

    @Test
    void repeatedReconciliationDoesNotExtendTtlOrChangeOtherStates() {
        long started = System.nanoTime();
        List<Integer> batches = reconcileThreeBatches();
        long elapsed = elapsedMillis(started);
        verifyResult("initial_restore", Set.of(), batches, elapsed);
        Map<Long, Long> expiryBefore = new HashMap<>();
        Map<Long, Instant> updatedBefore = new HashMap<>();
        waiting.forEach(fixture -> {
            expiryBefore.put(fixture.id(), expiresAtMillis(fixture));
            updatedBefore.put(fixture.id(), updatedAt(fixture));
        });

        started = System.nanoTime();
        List<Integer> repeatedBatches = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            repeatedBatches.add(reconciliation.reconcileWaitingRequests());
        }
        elapsed = elapsedMillis(started);
        verifyResult("repeated_reconcile", Set.of(), repeatedBatches, elapsed);
        assertThat(batches).containsExactly(100, 100, 5);
        assertThat(repeatedBatches).containsOnly(0);
        waiting.forEach(fixture -> {
            assertThat(expiresAtMillis(fixture)).as("반복 보정으로 TTL이 연장되면 안 됩니다")
                    .isCloseTo(expiryBefore.get(fixture.id()), within(50L));
            assertThat(updatedAt(fixture)).isEqualTo(updatedBefore.get(fixture.id()));
        });
    }

    private Fixture createFixture(MatchRequestStatus status) {
        String suffix = UUID.randomUUID().toString();
        User user = users.saveAndFlush(User.builder().email("recovery-" + suffix + "@test.com")
                .passwordHash("hashed").nickname("recovery-" + suffix).build());
        MatchRequest request = requests.saveAndFlush(MatchRequest.builder()
                .user(user).foodCategory("한식").mealAt(Instant.now().plusSeconds(3_600))
                .regionCode("11680").regionName("서울특별시 강남구")
                .locationName("테스트 위치").location(GEOMETRY.createPoint(new Coordinate(127.039, 37.501)))
                .searchRadius(3_000).desiredPersonalityTags(Set.of(PersonalityTag.GOOD_LISTENER,
                        PersonalityTag.FOOD_TALK, PersonalityTag.ENJOY_DESSERT))
                .matchingFormulaVersion("DESIRED_PERSONALITY_MATCH_V1").status(status).build());
        return new Fixture(request.getId(), user.getId(), status);
    }

    private void activateAll(Duration ttl) {
        for (Fixture fixture : waiting) {
            assertThat(waitingStore.restore(fixture.userId(), fixture.id(), 127.039, 37.501, ttl)).isTrue();
        }
    }

    private void ageRequests(List<Fixture> fixtures) {
        // 5분 대기 경과는 DB 시각으로 재현하고, Valkey TTL은 실제로 2초 뒤 만료시킵니다.
        fixtures.forEach(fixture -> jdbc.update(
                "UPDATE match_requests SET created_at = CURRENT_TIMESTAMP - INTERVAL '301 seconds', "
                        + "updated_at = CURRENT_TIMESTAMP - INTERVAL '301 seconds' WHERE id = ?", fixture.id()));
    }

    private List<Integer> reconcileThreeBatches() {
        return List.of(reconciliation.reconcileWaitingRequests(),
                reconciliation.reconcileWaitingRequests(), reconciliation.reconcileWaitingRequests());
    }

    private void verifyResult(String scenario, Set<Long> expectedExpired, List<Integer> batches, long elapsed) {
        long expired = waiting.stream().filter(fixture -> status(fixture) == MatchRequestStatus.EXPIRED).count();
        long restored = waiting.stream().filter(fixture -> status(fixture) == MatchRequestStatus.WAITING
                && hasCompleteEntry(fixture)).count();
        long wrong = waiting.stream().filter(fixture -> status(fixture) != (expectedExpired.contains(fixture.id())
                ? MatchRequestStatus.EXPIRED : MatchRequestStatus.WAITING)).count();
        wrong += controls.stream().filter(fixture -> status(fixture) != fixture.initialStatus()
                || !updatedAt(fixture).equals(controlUpdatedAt.get(fixture.id()))).count();
        long unprocessed = REQUEST_COUNT - expired - restored;
        System.out.printf("RECOVERY_RESULT scenario=%s requests=%d restored=%d expired=%d unprocessed=%d "
                        + "wrongStateChanges=%d repaired=%d elapsedMs=%d%n", scenario, REQUEST_COUNT,
                restored, expired, unprocessed, wrong, batches.stream().mapToInt(Integer::intValue).sum(), elapsed);
        assertThat(expired).isEqualTo(expectedExpired.size());
        assertThat(restored).isEqualTo(REQUEST_COUNT - expectedExpired.size());
        assertThat(unprocessed).isZero();
        assertThat(wrong).as("잘못된 DB 상태·수정 시각 변경 건수").isZero();
        for (Fixture fixture : controls) {
            assertThat(repairService.repair(fixture.id()))
                    .isEqualTo(RealtimeMatchWaitingReconciliationService.RepairResult.NOT_WAITING);
            assertEntryRemoved(fixture);
        }
        for (Fixture fixture : waiting) {
            if (expectedExpired.contains(fixture.id())) {
                assertEntryRemoved(fixture);
            } else {
                var point = redis.opsForGeo().position(GEO_KEY, Long.toString(fixture.id())).get(0);
                assertThat(point.getX()).isCloseTo(127.039, within(0.00001));
                assertThat(point.getY()).isCloseTo(37.501, within(0.00001));
                long remaining = waitingStore.remainingTtl(fixture.id()).orElseThrow().toMillis();
                long dbRemaining = Duration.ofMinutes(5).minus(Duration.between(updatedAt(fixture), Instant.now())).toMillis();
                assertThat(remaining).as("DB 잔여 대기 시간보다 TTL이 늘어나면 안 됩니다")
                        .isBetween(1L, dbRemaining + 100L);
            }
        }
    }

    private void assertEntryRemoved(Fixture fixture) {
        assertThat(redis.hasKey(requestKey(fixture.id()))).isFalse();
        assertThat(redis.hasKey("match:user:" + fixture.userId())).isFalse();
        assertThat(redis.hasKey("match:waiting:geo:entry:" + fixture.id())).isFalse();
        assertThat(redis.opsForZSet().score(GEO_KEY, Long.toString(fixture.id()))).isNull();
    }

    private boolean hasCompleteEntry(Fixture fixture) {
        return fixture.userId().toString().equals(redis.opsForValue().get(requestKey(fixture.id())))
                && Long.toString(fixture.id()).equals(redis.opsForValue().get("match:user:" + fixture.userId()))
                && Long.toString(fixture.id()).equals(redis.opsForValue().get("match:waiting:geo:entry:" + fixture.id()))
                && redis.opsForZSet().score(GEO_KEY, Long.toString(fixture.id())) != null
                && waitingStore.remainingTtl(fixture.id()).filter(ttl -> ttl.toMillis() > 0).isPresent();
    }

    private MatchRequestStatus status(Fixture fixture) {
        return MatchRequestStatus.valueOf(jdbc.queryForObject(
                "SELECT status FROM match_requests WHERE id = ?", String.class, fixture.id()));
    }

    private Instant updatedAt(Fixture fixture) {
        return jdbc.queryForObject("SELECT updated_at FROM match_requests WHERE id = ?",
                (rs, row) -> rs.getTimestamp(1).toInstant(), fixture.id());
    }

    private long expiresAtMillis(Fixture fixture) {
        return System.currentTimeMillis() + redis.getExpire(requestKey(fixture.id()), TimeUnit.MILLISECONDS);
    }

    private void awaitWaitingKeysExpired() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (waiting.stream().noneMatch(fixture -> Boolean.TRUE.equals(redis.hasKey(requestKey(fixture.id()))))) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Valkey 대기 키의 실제 TTL 만료를 기다리다 시간 초과했습니다.");
    }

    private void restartValkey() throws Exception {
        long started = System.nanoTime();
        docker("start", CONTAINER);
        ((LettuceConnectionFactory) redis.getConnectionFactory()).resetConnection();
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if ("PONG".equals(redis.execute(connection -> connection.ping(), true))) {
                    System.out.printf("VALKEY_RESTART elapsedMs=%d%n", elapsedMillis(started));
                    return;
                }
            } catch (org.springframework.dao.DataAccessException ignored) {
                // 실제 컨테이너 재기동과 Lettuce 재연결이 완료될 때까지 기다립니다.
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Valkey 재기동 후 연결 복구에 실패했습니다.");
    }

    private String docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("테스트 전용 컨테이너 제어 시간이 초과되었습니다.");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(process.exitValue()).as("테스트 전용 Docker 명령: %s", output).isZero();
        return output;
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private Set<Long> waitingIds() {
        Set<Long> ids = new HashSet<>();
        waiting.forEach(fixture -> ids.add(fixture.id()));
        return ids;
    }

    private List<Fixture> allFixtures() {
        List<Fixture> all = new ArrayList<>(waiting);
        all.addAll(controls);
        return all;
    }

    private static String requestKey(long id) {
        return "match:waiting:" + id;
    }

    private record Fixture(long id, UUID userId, MatchRequestStatus initialStatus) { }
}
