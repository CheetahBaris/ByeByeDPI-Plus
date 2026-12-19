package io.github.romanvht.byedpi.data

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineStatsAdviceTest {
    @Test
    fun parsesAdviceObject() {
        val s = EngineStats.fromJson(
            """{"running":true,"advice":{"torst":3,"tls_err":1,"redirect":2,"connect":0,"ret":5}}"""
        )!!
        assertEquals(3, s.advice.torst)
        assertEquals(1, s.advice.tlsErr)
        assertEquals(2, s.advice.redirect)
        assertEquals(0, s.advice.connect)
        assertEquals(5, s.advice.ret)
    }

    @Test
    fun missingAdviceObjectYieldsZeros() {
        val s = EngineStats.fromJson("""{"running":true}""")!!
        assertEquals(AdviceStats(), s.advice)
    }

    @Test
    fun partialAdviceObjectYieldsZerosForMissingKeys() {
        val s = EngineStats.fromJson("""{"running":true,"advice":{"torst":7}}""")!!
        assertEquals(7, s.advice.torst)
        assertEquals(0, s.advice.tlsErr)
        assertEquals(0, s.advice.ret)
    }
}