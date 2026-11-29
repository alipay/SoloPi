package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayControlFlowTest {

    @Test fun integerExpressionsUseLegacyIntWrapAndRejectOutOfRangeFactors() {
        assertEquals(7, ReplayControlFlow.evaluateInteger("1+2*3"))
        assertEquals(Int.MIN_VALUE, ReplayControlFlow.evaluateInteger("-2147483648"))
        assertThrows(NumberFormatException::class.java) { ReplayControlFlow.evaluateInteger("2147483648*0") }
        assertEquals(4, ReplayControlFlow.evaluateInteger("2147483647*2147483647*4"))
        assertEquals(Int.MIN_VALUE, ReplayControlFlow.evaluateInteger("2147483647+1"))
        assertEquals(Int.MAX_VALUE, ReplayControlFlow.evaluateInteger("-2147483648+-1"))
    }

    @Test
    fun variablesIfAndLoopExpandIntoResolvedToolSteps() {
        val steps = listOf(
            control(ReplayControlFlow.SET_VARIABLE, "name" to "count", "value" to "1", "type" to "integer"),
            control(ReplayControlFlow.IF, "expression" to "${'$'}{count}==1", "scope" to 1),
            tool("phone_input_text", "text" to "ready-${'$'}{count}"),
            control(ReplayControlFlow.WHILE, "expression" to "loop::3", "scope" to 2),
            tool("phone_click", "x" to 10, "y" to 20),
            control(ReplayControlFlow.SET_VARIABLE, "name" to "count", "value" to "${'$'}{count}+1", "type" to "integer"),
            tool("phone_input_text", "text" to "done-${'$'}{count}")
        )

        val expansion = ReplayControlFlow.expand(steps)

        assertEquals(5, expansion.steps.size)
        assertEquals("ready-1", expansion.steps.first().arguments["text"])
        assertEquals("done-4", expansion.steps.last().arguments["text"])
        assertEquals("4", expansion.variables["count"])
    }

    @Test
    fun breakAndContinueAffectOnlyContainingLoop() {
        val breakSteps = listOf(
            control(ReplayControlFlow.WHILE, "expression" to "loop::5", "scope" to 2),
            tool("phone_click", "x" to 1, "y" to 2),
            control(ReplayControlFlow.BREAK)
        )
        assertEquals(1, ReplayControlFlow.expand(breakSteps).steps.size)

        val continueSteps = listOf(
            control(ReplayControlFlow.WHILE, "expression" to "loop::3", "scope" to 3),
            tool("phone_click", "x" to 1, "y" to 2),
            control(ReplayControlFlow.CONTINUE),
            tool("phone_click", "x" to 3, "y" to 4)
        )
        assertEquals(3, ReplayControlFlow.expand(continueSteps).steps.size)
    }

    @Test
    fun invalidScopeAndUnboundedConditionFailClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            ReplayControlFlow.expand(listOf(control(ReplayControlFlow.IF, "expression" to "1==1", "scope" to 2)))
        }
        val infinite = listOf(
            control(ReplayControlFlow.WHILE, "expression" to "1==1", "scope" to 1, "max_iterations" to 2),
            tool("phone_click", "x" to 1, "y" to 2)
        )
        val error = assertThrows(IllegalArgumentException::class.java) { ReplayControlFlow.expand(infinite) }
        assertTrue(error.message.orEmpty().contains("max_iterations"))
    }

    @Test
    fun initialGlobalVariablesAndLengthAreSupported() {
        val expansion = ReplayControlFlow.expand(
            listOf(tool("phone_input_text", "text" to "${'$'}{user}:${'$'}{user.length}")),
            mapOf("user" to "SoloPi")
        )
        assertEquals("SoloPi:6", expansion.steps.single().arguments["text"])
    }

    private fun control(name: String, vararg args: Pair<String, Any?>) = TestStep(
        toolName = name,
        arguments = mapOf(*args)
    )

    private fun tool(name: String, vararg args: Pair<String, Any?>) = TestStep(
        toolName = name,
        arguments = mapOf(*args)
    )
}
