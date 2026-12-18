package com.prajanova.agent.core

import com.prajanova.agent.agent.tools.ALL_TOOLS
import org.junit.Assert.assertNotEquals
import org.junit.Test
import uniffi.nova_ffi.Decision

class CorePolicyTest {
    @Test
    fun everyAppToolIsInRustPolicyTable() {
        for (tool in ALL_TOOLS) {
            assertNotEquals(
                "Tool ${tool.spec.name} is missing from nova-policy TOOL_TABLE",
                Decision.REFUSE,
                CoreHolder.decide(tool.spec.name),
            )
        }
    }
}
