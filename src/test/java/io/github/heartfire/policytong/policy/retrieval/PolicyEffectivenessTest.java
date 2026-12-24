package io.github.heartfire.policytong.policy.retrieval;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class PolicyEffectivenessTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Test void validLabelDoesNotOverrideFutureImplementationDate() {
        var r = PolicyEffectiveness.evaluate("VALID", LocalDate.of(2026, 12, 28), null, DAY);
        assertEquals(PolicyEffectiveness.Status.NOT_YET_EFFECTIVE, r.status());
        assertEquals("尚未施行", r.label());
        assertTrue(r.basis().contains("2026-12-28"));
    }

    @Test void implementationDateOnAsOfIsEffective() {
        var r = PolicyEffectiveness.evaluate("VALID", DAY, null, DAY);
        assertEquals(PolicyEffectiveness.Status.EFFECTIVE, r.status());
    }

    @Test void implementationDateBeforeAsOfIsEffective() {
        var r = PolicyEffectiveness.evaluate("VALID", LocalDate.of(2026, 11, 20), null, DAY);
        assertEquals(PolicyEffectiveness.Status.EFFECTIVE, r.status());
    }

    @Test void unknownValidityWithPastImplementationDateIsEffective() {
        var r = PolicyEffectiveness.evaluate("UNKNOWN", LocalDate.of(2026, 11, 20), null, DAY);
        assertEquals(PolicyEffectiveness.Status.EFFECTIVE, r.status());
    }

    @Test void abolitionDateOnAsOfIsAbolished() {
        var r = PolicyEffectiveness.evaluate("VALID", LocalDate.of(2026, 1, 1), DAY, DAY);
        assertEquals(PolicyEffectiveness.Status.ABOLISHED, r.status());
        assertTrue(r.basis().contains("2026-12-16"));
    }

    @Test void futureAbolitionDateKeepsEffective() {
        var r = PolicyEffectiveness.evaluate("VALID", LocalDate.of(2026, 1, 1), LocalDate.of(2027, 1, 1), DAY);
        assertEquals(PolicyEffectiveness.Status.EFFECTIVE, r.status());
    }

    @Test void invalidStatusIsAbolishedEvenWithoutAbolitionDate() {
        var r = PolicyEffectiveness.evaluate("INVALID", LocalDate.of(2026, 1, 1), null, DAY);
        assertEquals(PolicyEffectiveness.Status.ABOLISHED, r.status());
        assertTrue(r.basis().contains("标注失效"));
    }

    @Test void invalidStatusTakesPrecedenceOverFutureImplementationDate() {
        var r = PolicyEffectiveness.evaluate("INVALID", LocalDate.of(2027, 1, 1), null, DAY);
        assertEquals(PolicyEffectiveness.Status.ABOLISHED, r.status());
    }

    @Test void futureImplementationAndFutureAbolitionIsNotYetEffective() {
        var r = PolicyEffectiveness.evaluate("VALID", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 6, 1), DAY);
        assertEquals(PolicyEffectiveness.Status.NOT_YET_EFFECTIVE, r.status());
    }

    @Test void validStatusWithoutDatesIsUnknown() {
        var r = PolicyEffectiveness.evaluate("VALID", null, null, DAY);
        assertEquals(PolicyEffectiveness.Status.UNKNOWN, r.status());
        assertEquals("资料未收录施行或废止日期", r.label());
    }

    @Test void nullStatusAndDatesIsUnknown() {
        var r = PolicyEffectiveness.evaluate(null, null, null, DAY);
        assertEquals(PolicyEffectiveness.Status.UNKNOWN, r.status());
    }
}
