package com.dekhbhaal.app.data.remote

import com.dekhbhaal.app.caretaker.AlertDecision
import com.dekhbhaal.app.caretaker.AlertPush
import com.dekhbhaal.app.caretaker.AlertRules
import com.dekhbhaal.app.core.PhoneRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlertRulesTest {

    @Test
    fun rule1AShedPhoneIgnoresAlerts() {
        assertEquals(AlertDecision.IGNORE, AlertRules.decide(PhoneRole.SHED, alreadySeen = false, acknowledged = false))
        assertEquals(AlertDecision.IGNORE, AlertRules.decide(null, alreadySeen = false, acknowledged = false))
    }

    @Test
    fun rule2ADuplicateDeliveryIsIgnored() =
        assertEquals(AlertDecision.IGNORE, AlertRules.decide(PhoneRole.CARETAKER, true, acknowledged = false))

    @Test
    fun rule3AnAcknowledgedIncidentStaysSilent() =
        assertEquals(AlertDecision.SILENT, AlertRules.decide(PhoneRole.CARETAKER, false, acknowledged = true))

    @Test
    fun rule4ANewAttemptAlerts() =
        assertEquals(AlertDecision.ALERT, AlertRules.decide(PhoneRole.CARETAKER, false, acknowledged = false))

    @Test
    fun incompleteOrForeignDataIsNotAnAlert() {
        val data = mapOf(
            "type" to "ALERT",
            "incidentId" to "i",
            "attemptId" to "a",
            "attemptType" to "INITIAL",
            "attemptNumber" to "1",
            "shedName" to "North",
            "occurredAt" to "2026-12-18T10:00:00Z",
        )
        assertEquals("North", AlertPush.from(data)?.shedName)
        assertNull(AlertPush.from(data - "attemptId"))
        assertNull(AlertPush.from(data + ("occurredAt" to "soon")))
        assertNull(AlertPush.from(data + ("type" to "OTHER")))
    }
}
