package com.prajanova.agent.brain.llm

import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.core.CoreHolder

internal fun ToolSpec.toOpenApiJson(): String = CoreHolder.toOpenApiJson(this)
