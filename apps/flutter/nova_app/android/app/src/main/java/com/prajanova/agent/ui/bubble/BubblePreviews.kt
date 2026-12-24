package com.prajanova.agent.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.prajanova.agent.platform.accessibility.HandBack
import com.prajanova.agent.platform.accessibility.ScreenTaskUi
import com.prajanova.agent.platform.bubble.BubbleCard
import com.prajanova.agent.platform.bubble.BubbleLook
import com.prajanova.agent.platform.bubble.BubbleStep
import com.prajanova.agent.platform.bubble.BubbleStepState

/*
 * One preview per bubble state (canvas boards BubbleIdle, BubbleListening, BubbleWorking, Bubble, BubbleResult,
 * TaskRunning, HandBack), for screenshots. They are plain composables: the `@Preview` annotation needs
 * `androidx.compose.ui:ui-tooling-preview`, which the app doesn't depend on (AGENTS.md: no new dependencies), so
 * render them from a screenshot test or a debug host, or add `@Preview` locally.
 */

/** The bubble with its card above it, right-aligned like the default spot, on the other app's grey. */
@Composable
private fun Scene(look: BubbleLook, card: BubbleCard?, level: Float = 0.4f) {
    Box(Modifier.width(390.dp).background(SCENE_GROUND).padding(16.dp)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (card != null) BubbleCardView(card, BubbleCardActions(), Modifier.width(358.dp))
            Box(Modifier.padding(end = 4.dp)) { BubbleButton(look, level) }
        }
    }
}

private val SCENE_GROUND = androidx.compose.ui.graphics.Color(0xFFEEF0F5)

@Composable
fun BubbleIdlePreview() = Scene(BubbleLook.Idle, null)

@Composable
fun BubbleListeningPreview() = Scene(BubbleLook.Listening, BubbleCard.Listening("Reply to this comment and say thanks for"))

@Composable
fun BubbleListeningEmptyPreview() = Scene(BubbleLook.Listening, BubbleCard.Listening(""))

@Composable
fun BubbleWorkingPreview() = Scene(
    BubbleLook.Working,
    BubbleCard.Working(
        "Turn on the torch and set a 5 minute timer",
        listOf(
            BubbleStep("Torch on", BubbleStepState.Done),
            BubbleStep("Setting a 5 minute timer", BubbleStepState.Running),
            BubbleStep("1 more action", BubbleStepState.Todo),
        ),
    ),
)

@Composable
fun BubbleApprovalPreview() = Scene(
    BubbleLook.Approval,
    BubbleCard.Confirm(
        input = "Reply to this comment and say thanks for the tip",
        title = "Tap Post in this app?",
        lines = listOf("Posting is public, so I check first."),
        verb = "Tap",
        danger = false,
        alwaysLabel = "Always allow Post in this app",
        shownAtMs = 0L,
    ),
)

@Composable
fun BubbleApprovalDeletePreview() = Scene(
    BubbleLook.Approval,
    BubbleCard.Confirm(
        input = "Delete my shopping note",
        title = "Delete Shopping?",
        lines = listOf("The note is gone for good."),
        verb = "Delete",
        danger = true,
        alwaysLabel = null,
        shownAtMs = 0L,
    ),
)

@Composable
fun BubbleSpeakingPreview() = Scene(BubbleLook.Speaking, BubbleCard.Result("The torch is on and a 5 minute timer is running.", failed = false))

@Composable
fun BubbleResultPreview() = Scene(
    BubbleLook.Speaking,
    BubbleCard.Result("Torch is on and your 5 minute timer is running.", failed = false, undoLabel = "Undo torch"),
)

@Composable
fun BubbleDonePreview() = Scene(
    BubbleLook.Done,
    BubbleCard.Result("The torch is on and a 5 minute timer is running.", failed = false, undoLabel = "Undo torch"),
)

@Composable
fun BubbleFailedPreview() = Scene(BubbleLook.Failed, BubbleCard.Result("The phone brain stopped, so I didn't finish.", failed = true))

@Composable
fun BubbleCloseTargetPreview() = Box(Modifier.background(SCENE_GROUND).padding(24.dp)) {
    Column(verticalArrangement = Arrangement.spacedBy(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CloseTargetView(over = false)
        CloseTargetView(over = true)
    }
}

@Composable
fun TaskRunningPreview() = Box(Modifier.width(390.dp).background(SCENE_GROUND).padding(16.dp)) {
    TaskBarView(ScreenTaskUi("A booking app", step = 3, label = "Picking the 8 pm table…"), onStop = {})
}

@Composable
fun HandBackPreview() = Box(Modifier.width(390.dp).background(SCENE_GROUND).padding(16.dp)) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        HandBackView(HandBack.SignIn, onStop = {}, onContinue = {})
        Box(Modifier.padding(end = 4.dp)) { BubbleButton(BubbleLook.Idle, 0f) }
    }
}

/** Every preview by board name, for a screenshot loop. */
val BUBBLE_PREVIEWS: Map<String, @Composable () -> Unit> = mapOf(
    "BubbleIdle" to { BubbleIdlePreview() },
    "BubbleListening" to { BubbleListeningPreview() },
    "BubbleListeningEmpty" to { BubbleListeningEmptyPreview() },
    "BubbleWorking" to { BubbleWorkingPreview() },
    "Bubble" to { BubbleApprovalPreview() },
    "BubbleDelete" to { BubbleApprovalDeletePreview() },
    "BubbleSpeaking" to { BubbleSpeakingPreview() },
    "BubbleResult" to { BubbleResultPreview() },
    "BubbleDone" to { BubbleDonePreview() },
    "BubbleFailed" to { BubbleFailedPreview() },
    "BubbleClose" to { BubbleCloseTargetPreview() },
    "TaskRunning" to { TaskRunningPreview() },
    "HandBack" to { HandBackPreview() },
)
