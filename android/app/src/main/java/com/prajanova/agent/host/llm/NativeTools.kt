package com.prajanova.agent.host.llm

import com.prajanova.agent.core.ToolSpec
import com.prajanova.agent.core.CoreHolder

internal fun ToolSpec.toOpenApiJson(): String = CoreHolder.toOpenApiJson(this)
