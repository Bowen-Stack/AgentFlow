package com.agentflow.workflow.trigger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantContext.TenantInfo;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.execution.ExecutionService;
import com.agentflow.workflow.workflow.WorkflowDefinitionMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/** 定时触发的语义：档位稳定、补偿有界、claim 独占、Redis 故障时 fail-open。 */
class TriggerServiceTest {

    private WorkflowTriggerMapper triggers;
    private WorkflowDefinitionMapper definitions;
    private ExecutionService executions;
    private ValueOperations<String, String> ops;
    private TriggerService service;

    @BeforeEach
    void setUp() {
        triggers = Mockito.mock(WorkflowTriggerMapper.class);
        executions = Mockito.mock(ExecutionService.class);
        definitions = Mockito.mock(WorkflowDefinitionMapper.class);
        var audit = Mockito.mock(AuditPublisher.class);
        var redis = Mockito.mock(StringRedisTemplate.class);
        ops = Mockito.mock(ValueOperations.class);
        Mockito.doReturn(ops).when(redis).opsForValue();
        service = new TriggerService(triggers, definitions, executions, audit, redis);
    }

    @Test
    void minuteKeyIsTruncatedToTheMinute() {
        Instant first = Instant.parse("2026-11-20T01:00:07Z");
        Instant second = Instant.parse("2026-11-20T01:00:59Z");

        assertEquals("2026-11-20T09:00", TriggerService.minuteOf("Asia/Shanghai", first));
        assertEquals(TriggerService.minuteOf("Asia/Shanghai", first),
                TriggerService.minuteOf("Asia/Shanghai", second));
    }

    @Test
    void minuteKeyFollowsTheTriggerTimezone() {
        Instant instant = Instant.parse("2026-11-20T01:00:07Z");

        assertEquals("2026-11-20T01:00", TriggerService.minuteOf("UTC", instant));
        assertEquals("2026-11-19T20:00", TriggerService.minuteOf("America/New_York", instant));
    }

    @Test
    void twoScansInTheSameSlotUseOneIdempotencyKey() {
        when(executions.triggerFromExternal(anyString(), anyString(), anyString(), isNull(),
                anyString(), any(), anyString()))
                .thenReturn(new ExecutionService.TriggerResult("e-1", "PENDING", false));
        var row = schedule("tr-1", "0 9 * * *", null);
        Instant slot = Instant.parse("2026-11-20T01:00:00Z");

        service.fireSchedule(row, Instant.parse("2026-11-20T01:00:07Z"), slot);
        service.fireSchedule(row, Instant.parse("2026-11-20T01:00:41Z"), slot);

        // 键来自档位而不是扫描时刻：两个副本在不同秒扫到，也指向同一条执行
        verify(executions, Mockito.times(2)).triggerFromExternal(eq("t-1"), eq("system:schedule"),
                eq("d-1"), isNull(), eq("sched-tr-1-2026-11-20T09:00"), any(), eq("sched-tr-1"));
    }

    @Test
    void firingRecordsBothTheWallClockAndTheSlot() {
        when(executions.triggerFromExternal(anyString(), anyString(), anyString(), isNull(),
                anyString(), any(), anyString()))
                .thenReturn(new ExecutionService.TriggerResult("e-1", "PENDING", false));
        var row = schedule("tr-1", "0 9 * * *", null);
        Instant slot = Instant.parse("2026-11-20T01:00:00Z");

        service.fireSchedule(row, Instant.parse("2026-11-20T01:37:00Z"), slot);

        // 真正跑的时间与代表的档位分开记：两者之差就是补偿延迟
        verify(triggers).markFired(eq("tr-1"), eq(Timestamp.from(Instant.parse(
                "2026-11-20T01:37:00Z"))), eq(Timestamp.from(slot)));
    }

    @Test
    void dueSlotIsNullBeforeTheNextOccurrence() {
        var row = schedule("tr-1", "0 9 * * *",
                Timestamp.from(Instant.parse("2026-11-20T01:00:00Z")));

        assertNull(service.dueSlot(row, Instant.parse("2026-11-20T05:00:00Z")));
    }

    @Test
    void dueSlotFiresTheCurrentMinuteForAFreshTrigger() {
        var row = schedule("tr-1", "* * * * *", null);

        // 新建的触发器以「一分钟前」为起点，所以整分扫描时只可能命中当前这一档
        assertEquals(Instant.parse("2026-11-20T01:00:00Z"),
                service.dueSlot(row, Instant.parse("2026-11-20T01:00:20Z")));
        assertNull(service.dueSlot(schedule("tr-2", "0 10 * * *", null),
                Instant.parse("2026-11-20T01:00:20Z")));
    }

    @Test
    void missedWindowsCatchUpWithTheMostRecentSlotOnly() {
        // 每分钟一档，停机 3 分钟：补的是最近一档，而不是把 3 档都重放
        var row = schedule("tr-1", "* * * * *",
                Timestamp.from(Instant.parse("2026-11-20T00:57:00Z")));

        assertEquals(Instant.parse("2026-11-20T01:00:00Z"),
                service.dueSlot(row, Instant.parse("2026-11-20T01:00:20Z")));
    }

    @Test
    void catchUpWindowIsBoundedToTheLastDay() {
        // 停机一周的日报：只回看 24 小时，补跑今天这一档，不追一周前的
        var row = schedule("tr-1", "0 9 * * *",
                Timestamp.from(Instant.parse("2026-11-13T01:00:00Z")));

        assertEquals(Instant.parse("2026-11-20T01:00:00Z"),
                service.dueSlot(row, Instant.parse("2026-11-20T01:05:00Z")));
    }

    @Test
    void slotStopsAtTheCurrentMinuteEvenForAFrequentCron() {
        // 每 15 分钟一档、停机 40 分钟：落在窗口内，取最近一档（01:00），不是 00:15
        var row = schedule("tr-1", "*/15 * * * *",
                Timestamp.from(Instant.parse("2026-11-20T00:20:00Z")));

        assertEquals(Instant.parse("2026-11-20T01:00:00Z"),
                service.dueSlot(row, Instant.parse("2026-11-20T01:01:00Z")));
    }

    @Test
    void nextSlotsAreRenderedInTheTriggerTimezone() {
        List<String> times = TriggerService.nextSlots("0 9 * * *", "Asia/Shanghai",
                Instant.parse("2026-11-20T01:30:00Z"), 2);

        assertEquals(List.of("2026-11-21 09:00", "2026-11-22 09:00"), times);
        assertEquals(List.of("2026-11-20 09:00", "2026-11-21 09:00"),
                TriggerService.nextSlots("0 9 * * *", "UTC",
                        Instant.parse("2026-11-20T01:30:00Z"), 2));
    }

    @Test
    void previewAcceptsSubMinuteCron() {
        when(definitions.findByIdAndTenant("d-1", "t-1")).thenReturn(definition());

        var tenant = new TenantInfo("t-1", "u-1", "EDITOR");
        var preview = service.previewCron(tenant, "d-1", "*/5 * * * * *", null, 3);

        // 秒级 cron 直接接受，预览按秒渲染出档位（而不是截到分钟）
        assertEquals("*/5 * * * * *", preview.cron());
        assertEquals(3, preview.times().size());
        assertTrue(preview.times().get(0).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),
                preview.times().get(0));
    }

    @Test
    void subMinuteSlotsUseSecondPrecisionIdempotencyKeys() {
        when(executions.triggerFromExternal(anyString(), anyString(), anyString(), isNull(),
                anyString(), any(), anyString()))
                .thenReturn(new ExecutionService.TriggerResult("e-1", "PENDING", false));
        var row = schedule("tr-1", "*/10 * * * * *", null);
        Instant slot = Instant.parse("2026-11-20T01:00:10Z");

        service.fireSchedule(row, Instant.parse("2026-11-20T01:00:12Z"), slot);

        // 秒级档位精确到秒：同一分钟内的 01:00:00 与 01:00:10 是两个不同的幂等键
        verify(executions).triggerFromExternal(eq("t-1"), eq("system:schedule"),
                eq("d-1"), isNull(), eq("sched-tr-1-2026-11-20T09:00:10"), any(),
                eq("sched-tr-1"));
    }

    @Test
    void subMinuteDetectionFollowsTheSecondsField() {
        assertTrue(TriggerService.isSubMinute("*/5 * * * * *"));
        assertTrue(TriggerService.isSubMinute("30 * * * * *"));
        assertFalse(TriggerService.isSubMinute("0 * * * * *"));
        assertFalse(TriggerService.isSubMinute("* * * * *"));
        assertFalse(TriggerService.isSubMinute(null));
    }

    @Test
    void slotKeyKeepsSecondPrecisionOnlyForSubMinuteCrons() {
        Instant slot = Instant.parse("2026-11-20T01:00:07Z");

        assertEquals("2026-11-20T09:00:07", TriggerService.slotOf("Asia/Shanghai", slot, true));
        assertEquals("2026-11-20T09:00", TriggerService.slotOf("Asia/Shanghai", slot, false));
    }

    @Test
    void previewNormalizesFiveFieldCronAndReturnsTheNextSlots() {
        when(definitions.findByIdAndTenant("d-1", "t-1")).thenReturn(definition());

        var preview = service.previewCron(new TenantInfo("t-1", "u-1", "EDITOR"),
                "d-1", "0 9 * * *", "Asia/Shanghai", 3);

        // 5 段归一成秒位为 0 的 6 段，前端回填的是这个规范形式
        assertEquals("0 0 9 * * *", preview.cron());
        assertEquals(3, preview.times().size());
        assertTrue(preview.times().get(0).matches("\\d{4}-\\d{2}-\\d{2} 09:00"),
                preview.times().get(0));
    }

    @Test
    void previewClampsTheRequestedCount() {
        when(definitions.findByIdAndTenant("d-1", "t-1")).thenReturn(definition());

        var preview = service.previewCron(new TenantInfo("t-1", "u-1", "EDITOR"),
                "d-1", "0 9 * * *", null, 200);

        assertEquals(20, preview.times().size());
        assertEquals("Asia/Shanghai", preview.timezone());
    }

    @Test
    void claimWinsOnlyOnce() {
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(true)
                .thenReturn(false);
        Instant now = Instant.parse("2026-11-20T01:00:07Z");

        assertTrue(service.claimFire("tr-1", now));
        assertFalse(service.claimFire("tr-1", now));
    }

    @Test
    void claimFailsOpenWhenRedisIsDown() {
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new IllegalStateException("redis down"));

        assertTrue(service.claimFire("tr-1", Instant.now()));
    }

    @Test
    void scheduledRowKeepsItsVariables() {
        // 触发器上配的固定入参要随每次触发一起下发，不能被空 payload 覆盖
        var row = new WorkflowTriggerMapper.Row("tr-1", "d-1", "t-1", "SCHEDULE", "tok", "sec",
                "0 9 * * *", "Asia/Shanghai", "{\"question\":\"日报\"}", null, true,
                "CATCH_UP_LATEST", null, null, null, "u-1", null, null);
        when(executions.triggerFromExternal(anyString(), anyString(), anyString(), isNull(),
                anyString(), any(), anyString()))
                .thenReturn(new ExecutionService.TriggerResult("e-1", "PENDING", false));

        service.fireSchedule(row, Instant.parse("2026-11-20T01:00:07Z"),
                Instant.parse("2026-11-20T01:00:00Z"));

        var captor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(executions).triggerFromExternal(anyString(), anyString(), anyString(), isNull(),
                anyString(), captor.capture(), anyString());
        assertEquals("日报", captor.getValue().get("question"));
    }

    @Test
    void skipPolicyConsumesTheMissedSlotsWithoutFiringAny() {
        // 每 15 分钟一档、停机 45 分钟：三档全放弃，游标推到最近一档
        var row = schedule("tr-1", "*/15 * * * *", MisfirePolicy.SKIP,
                Timestamp.from(Instant.parse("2026-11-20T00:15:00Z")), null);

        var plan = service.dueSlots(row, Instant.parse("2026-11-20T01:01:00Z"));

        assertTrue(plan.slots().isEmpty());
        assertEquals(Instant.parse("2026-11-20T01:00:00Z"), plan.consumeTo());
        assertEquals(3, plan.skipped());
        assertFalse(plan.isEmpty());
    }

    @Test
    void skipAdvancesTheCursorSoTheSameSlotsAreNotReplayedEveryRound() {
        // 跳过一次之后，last_slot_at 停在 01:00；下一轮不该再把 01:00 之前那些档位算一遍
        var row = schedule("tr-1", "*/15 * * * *", MisfirePolicy.SKIP,
                Timestamp.from(Instant.parse("2026-11-20T00:15:00Z")),
                Timestamp.from(Instant.parse("2026-11-20T01:00:00Z")));

        assertTrue(service.dueSlots(row, Instant.parse("2026-11-20T01:05:00Z")).isEmpty());
    }

    @Test
    void skipWritesOnlyTheSlotCursorNotTheFiredAt() {
        var row = schedule("tr-1", "* * * * *", MisfirePolicy.SKIP,
                Timestamp.from(Instant.parse("2026-11-20T00:57:00Z")), null);
        Instant now = Instant.parse("2026-11-20T01:00:20Z");
        var plan = service.dueSlots(row, now);

        service.skipMissed(row, now, plan);

        // 跳过不是触发：不改 last_fired_at，界面上的「上次触发」才不会撒谎
        verify(triggers).markSkipped(eq("tr-1"), eq(Timestamp.from(plan.consumeTo())));
        verify(triggers, Mockito.never()).markFired(anyString(), any(), any());
    }

    @Test
    void catchUpAllReplaysEveryMissedSlotInOrder() {
        var row = schedule("tr-1", "*/15 * * * *", MisfirePolicy.CATCH_UP_ALL,
                Timestamp.from(Instant.parse("2026-11-19T23:30:00Z")), null);

        var plan = service.dueSlots(row, Instant.parse("2026-11-20T00:01:00Z"));

        // 23:45 / 00:00 两档，按时间升序回放：先补老账再补新账
        assertEquals(List.of(Instant.parse("2026-11-19T23:45:00Z"),
                Instant.parse("2026-11-20T00:00:00Z")), plan.slots());
        assertEquals(0, plan.skipped());
        assertNull(plan.consumeTo());
    }

    @Test
    void catchUpAllIsBoundedAndDropsTheOldestSlots() {
        // 每分钟一档、停机 30 分钟：只回放最近 20 档，剩下 10 档记在 skipped 里
        var row = schedule("tr-1", "* * * * *", MisfirePolicy.CATCH_UP_ALL,
                Timestamp.from(Instant.parse("2026-11-20T00:30:00Z")), null);

        var plan = service.dueSlots(row, Instant.parse("2026-11-20T01:00:30Z"));

        assertEquals(20, plan.slots().size());
        assertEquals(10, plan.skipped());
        assertEquals(Instant.parse("2026-11-20T00:41:00Z"), plan.slots().get(0));
        assertEquals(Instant.parse("2026-11-20T01:00:00Z"),
                plan.slots().get(plan.slots().size() - 1));
    }

    @Test
    void deferredCatchUpKeepsTheUntouchedSlotsForTheNextRound() {
        // 补跑到第 1 档就被并发上限挡住：last_fired_at 是扫描时刻 12:46:23（晚于档位），
        // 游标必须停在档位 12:43，否则 12:44~12:46 这三档会被「较大值」直接跳过、永久丢掉
        var row = schedule("tr-1", "* * * * *", MisfirePolicy.CATCH_UP_ALL,
                Timestamp.from(Instant.parse("2026-11-20T12:46:23Z")),
                Timestamp.from(Instant.parse("2026-11-20T12:43:00Z")));

        var plan = service.dueSlots(row, Instant.parse("2026-11-20T12:47:30Z"));

        assertEquals(List.of(Instant.parse("2026-11-20T12:44:00Z"),
                Instant.parse("2026-11-20T12:45:00Z"),
                Instant.parse("2026-11-20T12:46:00Z"),
                Instant.parse("2026-11-20T12:47:00Z")), plan.slots());
        assertEquals(0, plan.skipped());
    }

    @Test
    void firstRunIgnoresSkipPolicy() {
        // 刚建的触发器没「错过」过什么，即使选了 SKIP 也该跑当前这一档
        var row = schedule("tr-1", "* * * * *", MisfirePolicy.SKIP, null, null);

        assertEquals(List.of(Instant.parse("2026-11-20T01:00:00Z")),
                service.dueSlots(row, Instant.parse("2026-11-20T01:00:20Z")).slots());
    }

    @Test
    void subMinuteCronDowntimeScansBackFromNowForLatestSlot() {
        // AF3-21：秒级 cron 停机 3 小时（10800 档）远超过单轮扫描上限，
        // 最近档位必须是从 now 反推的 01:00:20 而不是 base+1500 秒的旧档位
        var row = schedule("tr-1", "* * * * * *", MisfirePolicy.CATCH_UP_LATEST,
                Timestamp.from(Instant.parse("2026-11-19T22:00:00Z")), null);
        Instant now = Instant.parse("2026-11-20T01:00:20Z");

        var plan = service.dueSlots(row, now);

        assertEquals(List.of(Instant.parse("2026-11-20T01:00:20Z")), plan.slots());
    }

    @Test
    void subMinuteCronCatchUpAllReplaysMostRecentSlotsInOrder() {
        var row = schedule("tr-1", "* * * * * *", MisfirePolicy.CATCH_UP_ALL,
                Timestamp.from(Instant.parse("2026-11-19T22:00:00Z")), null);
        Instant now = Instant.parse("2026-11-20T01:00:20Z");

        var plan = service.dueSlots(row, now);

        assertEquals(20, plan.slots().size());
        assertEquals(Instant.parse("2026-11-20T01:00:01Z"), plan.slots().get(0));
        assertEquals(Instant.parse("2026-11-20T01:00:20Z"),
                plan.slots().get(plan.slots().size() - 1));
    }

    @Test
    void oversizedWebhookBodyIsRejectedBeforeParsing() {
        stubWebhook("tr-big", "sec");
        String big = "{\"k\":\"" + "x".repeat(70_000) + "\"}";

        var error = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-big", big, null, null, null, null));

        assertEquals(ErrorCode.COM_PAYLOAD_001, error.errorCode());
        assertEquals(413, error.errorCode().status().value());
        verify(executions, never()).triggerFromExternal(anyString(), anyString(), anyString(),
                isNull(), anyString(), any(), anyString());
    }

    @Test
    void malformedWebhookJsonReturns400NotConflict() {
        stubWebhook("tr-bad", "sec");

        var error = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-bad", "not-json", null, null, null, null));

        assertEquals(ErrorCode.COM_VALIDATION_001, error.errorCode());
        assertEquals(400, error.errorCode().status().value());
    }

    @Test
    void unknownPolicyIsRejectedOnWrite() {
        var error = assertThrows(BusinessException.class, () -> MisfirePolicy.require("CATCHUP"));

        assertTrue(error.getMessage().contains("misfirePolicy"), error.getMessage());
    }

    @Test
    void unknownPolicyFallsBackToTheDefaultOnRead() {
        // 老数据 / 手改过的行不该把整轮扫描打断
        assertEquals(MisfirePolicy.CATCH_UP_LATEST, MisfirePolicy.parseOrDefault("catch-up"));
        assertEquals(MisfirePolicy.DEFAULT, MisfirePolicy.parseOrDefault(null));
        assertEquals(MisfirePolicy.SKIP, MisfirePolicy.parseOrDefault(" skip "));
    }

    @Test
    void triggerSecretIsRevealedOnlyOnCreateAndRotate() throws Exception {
        when(definitions.findByIdAndTenant("d-1", "t-1")).thenReturn(definition());
        var stored = new AtomicReference<WorkflowTriggerMapper.Row>();
        Mockito.doAnswer(invocation -> {
            WorkflowTriggerMapper.Row r = invocation.getArgument(0);
            stored.set(new WorkflowTriggerMapper.Row(r.id(), r.definitionId(), r.tenantId(),
                    r.triggerType(), r.token(), r.secret(), r.cronExpr(), r.timezone(),
                    r.variablesJson(), r.versionId(), r.enabled(), r.requireSignature(),
                    r.misfirePolicy(), r.lastFiredAt(), r.lastSlotAt(), r.lastOutcome(),
                    r.createdBy(), r.createdAt(), r.updatedAt()));
            return 1;
        }).when(triggers).insert(any());
        when(triggers.findByIdAndTenant(anyString(), eq("t-1")))
                .thenAnswer(invocation -> stored.get());
        when(triggers.listByDefinition("d-1", "t-1"))
                .thenAnswer(invocation -> List.of(stored.get()));
        var tenant = new TenantInfo("t-1", "u-1", "EDITOR");

        var created = service.create(tenant, "d-1", "WEBHOOK", null, null, Map.of());

        assertEquals(stored.get().secret(), created.secret());
        assertTrue(created.hasSecret());
        assertEquals(stored.get().token(), created.token());
        assertTrue(created.requireSignature(), "new triggers require signatures by default");

        var listed = service.list(tenant, "d-1").get(0);
        assertNull(listed.secret(), "list 不得回传签名密钥明文");
        assertTrue(listed.hasSecret(), "list 仍需告诉前端密钥已设置");
        assertEquals(created.token(), listed.token(), "token 是入口地址的一部分，管理页需要展示");

        var patched = service.patch(tenant, created.id(), false, null, null, null);
        assertNull(patched.secret(), "patch 不得回传签名密钥明文");
        assertTrue(patched.hasSecret());
        assertEquals(created.token(), patched.token());

        // rotate 一次性回传新密钥，且与创建时的旧密钥不同
        var rotated = new AtomicReference<WorkflowTriggerMapper.Row>();
        Mockito.doAnswer(invocation -> {
            var old = stored.get();
            rotated.set(new WorkflowTriggerMapper.Row(old.id(), old.definitionId(),
                    old.tenantId(), old.triggerType(), invocation.getArgument(2),
                    invocation.getArgument(3), old.cronExpr(), old.timezone(),
                    old.variablesJson(), old.versionId(), old.enabled(),
                    old.requireSignature(), old.misfirePolicy(), old.lastFiredAt(),
                    old.lastSlotAt(), old.lastOutcome(), old.createdBy(), old.createdAt(),
                    old.updatedAt()));
            return 1;
        }).when(triggers).rotate(eq(created.id()), eq("t-1"), anyString(), anyString());
        when(triggers.findByIdAndTenant(created.id(), "t-1"))
                .thenAnswer(invocation -> rotated.get() == null ? stored.get() : rotated.get());

        var rotatedView = service.rotate(tenant, created.id());

        assertEquals(rotated.get().secret(), rotatedView.secret());
        assertNotEquals(created.secret(), rotatedView.secret());
        assertTrue(rotatedView.hasSecret());
        var afterRotate = service.list(tenant, "d-1").get(0);
        assertNull(afterRotate.secret());
    }

    @Test
    void signedWebhookRequiresTimestampNonceAndBindsNonceIntoHmac() throws Exception {
        var row = stubWebhook("tr-w", "top-secret");
        String body = "{\"question\":\"hi\"}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = "nonce-12345678";
        String good = "sha256=" + hmacHex(row.secret(), ts + "." + nonce + "." + body);

        var noTimestamp = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-w", body, good, null, nonce, null));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, noTimestamp.errorCode());

        var noNonce = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-w", body, good, ts, null, null));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, noNonce.errorCode());

        // 旧规范串 timestamp.body（未绑定 nonce）必须失效
        String legacy = "sha256=" + hmacHex(row.secret(), ts + "." + body);
        var oldCanonical = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-w", body, legacy, ts, nonce, null));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, oldCanonical.errorCode());

        var result = service.fireWebhook("tok-tr-w", body, good, ts, nonce, null);
        assertEquals("e-1", result.executionId());
        verify(ops).setIfAbsent(eq("af:hook:nonce:tr-w:" + nonce), eq(ts), any(Duration.class));
    }

    @Test
    void signedWebhookRejectsReplayedNonceBeforeTriggering() throws Exception {
        var row = stubWebhook("tr-w", "top-secret");
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(true).thenReturn(false);
        String body = "{\"question\":\"hi\"}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = "nonce-replay-001";
        String sig = "sha256=" + hmacHex(row.secret(), ts + "." + nonce + "." + body);

        assertEquals("e-1", service.fireWebhook("tok-tr-w", body, sig, ts, nonce, null)
                .executionId());

        var replay = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-w", body, sig, ts, nonce, null));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, replay.errorCode());
        verify(executions, Mockito.times(1)).triggerFromExternal(anyString(), anyString(),
                anyString(), isNull(), anyString(), any(), anyString());
    }

    @Test
    void unsignedWebhookStillWorksWithoutSignatureTimestampOrNonce() {
        var row = stubWebhook("tr-w", "top-secret");

        var result = service.fireWebhook("tok-tr-w", "{\"question\":\"hi\"}", null, null, null,
                null);

        assertEquals("e-1", result.executionId());
        verify(ops, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
        assertEquals("top-secret", row.secret());
    }

    @Test
    void webhookRateLimitFailsOpenWhenRedisIsDown() {
        var row = stubWebhook("tr-w", "top-secret");
        when(ops.increment(anyString())).thenThrow(new IllegalStateException("redis down"));

        var result = service.fireWebhook("tok-tr-w", "{}", null, null, null, null);

        assertEquals("e-1", result.executionId());
        assertEquals("top-secret", row.secret());
    }

    @Test
    void nonceStoreFailureFailsClosedForSignedRequests() throws Exception {
        var row = stubWebhook("tr-w", "top-secret");
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new IllegalStateException("redis down"));
        String body = "{}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = "nonce-redis-001";
        String sig = "sha256=" + hmacHex(row.secret(), ts + "." + nonce + "." + body);

        var error = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-w", body, sig, ts, nonce, null));

        assertEquals(ErrorCode.WF_STATE_001, error.errorCode());
        verify(executions, never()).triggerFromExternal(anyString(), anyString(), anyString(),
                isNull(), anyString(), any(), anyString());
    }

    @Test
    void explicitOptOutOfRequireSignatureIsHonored() {
        when(definitions.findByIdAndTenant("d-1", "t-1")).thenReturn(definition());
        var stored = new AtomicReference<WorkflowTriggerMapper.Row>();
        Mockito.doAnswer(invocation -> {
            WorkflowTriggerMapper.Row r = invocation.getArgument(0);
            stored.set(r);
            return 1;
        }).when(triggers).insert(any());
        when(triggers.findByIdAndTenant(anyString(), eq("t-1")))
                .thenAnswer(invocation -> stored.get());

        var created = service.create(new TenantInfo("t-1", "u-1", "EDITOR"), "d-1",
                "WEBHOOK", null, null, null, false);

        assertFalse(created.requireSignature());
        assertFalse(stored.get().requireSignature());
    }

    @Test
    void viewerListMasksWebhookTokenWhileEditorSeesFullToken() {
        var row = new WorkflowTriggerMapper.Row("tr-list", "d-1", "t-1", "WEBHOOK",
                "abcdefghijklmnopqrstuvwxyz123456", "sec", null, "Asia/Shanghai", null,
                null, true, true, "CATCH_UP_LATEST", null, null, null, "u-1", null, null);
        when(definitions.findByIdAndTenant("d-1", "t-1")).thenReturn(definition());
        when(triggers.listByDefinition("d-1", "t-1")).thenReturn(List.of(row));

        var viewerView = service.list(new TenantInfo("t-1", "u-view", "VIEWER"), "d-1").get(0);
        var editorView = service.list(new TenantInfo("t-1", "u-edit", "EDITOR"), "d-1").get(0);

        assertEquals("abcdefghijklmnopqrstuvwxyz123456", editorView.token());
        assertNotEquals("abcdefghijklmnopqrstuvwxyz123456", viewerView.token());
        assertTrue(viewerView.token().startsWith("abcd"));
        assertTrue(viewerView.token().endsWith("3456"));
        assertTrue(viewerView.token().contains("****"));
        assertTrue(viewerView.requireSignature());
    }

    @Test
    void webhookIdempotencyKeyIsScopedByTrigger() {
        stubWebhook("tr-w", "top-secret");
        service.fireWebhook("tok-tr-w", "{}", null, null, null, "shared-key");
        service.fireWebhook("tok-tr-w", "{}", null, null, null, "shared-key");

        verify(executions, Mockito.times(2)).triggerFromExternal(eq("t-1"),
                eq("system:webhook"), eq("d-1"), isNull(),
                eq("hook-tr-w-shared-key"), any(), eq("hook-tr-w"));
    }

    @Test
    void unsignedRequestToSignatureRequiredTriggerIsRejectedExplicitly() {
        var row = new WorkflowTriggerMapper.Row("tr-sig", "d-1", "t-1", "WEBHOOK",
                "tok-tr-sig", "top-secret", null, "Asia/Shanghai", null, null, true, true,
                "CATCH_UP_LATEST", null, null, null, "u-1", null, null);
        when(triggers.findByToken("tok-tr-sig")).thenReturn(row);

        var error = assertThrows(BusinessException.class, () -> service.fireWebhook(
                "tok-tr-sig", "{}", null, null, null, null));

        assertEquals(ErrorCode.WF_FORBIDDEN_001, error.errorCode());
        assertTrue(error.getMessage().contains("X-AF-Signature is required"));
        verify(executions, never()).triggerFromExternal(anyString(), anyString(), anyString(),
                isNull(), anyString(), any(), anyString());
    }

    @Test
    void viewerCannotPreviewCron() {
        var error = assertThrows(BusinessException.class, () -> service.previewCron(
                new TenantInfo("t-1", "u-view", "VIEWER"), "d-1", "0 9 * * *", null, 3));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, error.errorCode());
    }

    private WorkflowTriggerMapper.Row stubWebhook(String id, String secret) {
        var row = new WorkflowTriggerMapper.Row(id, "d-1", "t-1", "WEBHOOK", "tok-" + id,
                secret, null, "Asia/Shanghai", null, null, true, "CATCH_UP_LATEST",
                null, null, null, "u-1", null, null);
        when(triggers.findByToken("tok-" + id)).thenReturn(row);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(executions.triggerFromExternal(anyString(), anyString(), anyString(), isNull(),
                anyString(), any(), anyString()))
                .thenReturn(new ExecutionService.TriggerResult("e-1", "PENDING", false));
        return row;
    }

    private static String hmacHex(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    private static WorkflowTriggerMapper.Row schedule(String id, String cron,
                                                      Timestamp lastFiredAt) {
        return schedule(id, cron, MisfirePolicy.CATCH_UP_LATEST, lastFiredAt, null);
    }

    private static WorkflowTriggerMapper.Row schedule(String id, String cron,
                                                      MisfirePolicy policy,
                                                      Timestamp lastFiredAt,
                                                      Timestamp lastSlotAt) {
        return new WorkflowTriggerMapper.Row(id, "d-1", "t-1", "SCHEDULE", "tok", "sec",
                cron, "Asia/Shanghai", null, null, true, policy.name(), lastFiredAt, lastSlotAt,
                null, "u-1", null, null);
    }

    private static WorkflowDefinitionMapper.DefinitionRow definition() {
        return new WorkflowDefinitionMapper.DefinitionRow(1L, "d-1", "t-1", "日报", null,
                "PUBLISHED", "v-1", 0, null, null, "u-1", null, null);
    }
}
