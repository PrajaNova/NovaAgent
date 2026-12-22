package com.prajanova.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.design.CardShape

enum class ComposerMode(
    val label: String,
    val icon: ImageVector,
    val placeholder: String,
    val attachDescription: String,
) {
    WIDGET("Make a widget", GlassIcons.Widgets, "Describe your widget", "Add attachment"),
    VIDEO("Create video", GlassIcons.Movie, "Describe a video", "Add reference frame"),
    MUSIC("Create music", GlassIcons.MusicNote, "Describe a track", "Add audio reference"),
    RESEARCH("Deep research", GlassIcons.TravelExplore, "Topic to research", "Add source file"),
}

private data class StarterIdea(
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val prompt: String,
)

private data class OptionGroup(
    val options: List<String>,
    val selected: String?,
    val onSelect: (String) -> Unit,
)

private val WIDGET_SIZES = listOf("Small 2×2", "Wide 4×2", "Tall 4×4")
private val VIDEO_ASPECTS = listOf("16:9", "9:16")
private val VIDEO_LENGTHS = listOf("8s", "15s")
private val MUSIC_STYLES = listOf("Lo-fi", "Piano", "Ambient", "Acoustic")

private val WIDGET_IDEAS = listOf(
    StarterIdea(GlassIcons.WaterDrop, "Water tracker", "Quick +250 ml tap", "Water tracker with +250 ml quick tap and daily 2 L goal"),
    StarterIdea(GlassIcons.Calendar, "Next event", "Countdown & join", "Next calendar event with countdown and meeting link"),
    StarterIdea(GlassIcons.CheckCircle, "Habit streak", "One-tap check-in", "Daily habit streak counter for reading 20 minutes"),
    StarterIdea(GlassIcons.PartlyCloudyDay, "Rain outlook", "Next 6 hours", "Minimal weather card with rain chance for the next 6 hours"),
)

private val VIDEO_IDEAS = listOf(
    StarterIdea(GlassIcons.Landscape, "Misty pine ridge at dawn", "Slow aerial pan · natural light", "Slow pan over a misty pine ridge at dawn, soft golden light breaking through"),
    StarterIdea(GlassIcons.Rainy, "Rainy city crosswalk", "Handheld · wet reflections", "Rainy Tokyo crosswalk at dusk with warm neon reflections on wet asphalt"),
    StarterIdea(GlassIcons.LocalCafe, "Morning coffee pour", "Macro · warm steam", "Macro pour-over coffee brewing in a glass carafe, rising steam in morning sun"),
)

private val MUSIC_IDEAS = listOf(
    StarterIdea(GlassIcons.Headphones, "Late-night study loop", "78 BPM · Rhodes & vinyl", "Warm late-night lo-fi beat with dusty Rhodes chords and soft vinyl crackle"),
    StarterIdea(GlassIcons.Piano, "Quiet felt piano", "64 BPM · instrumental", "Solo felt piano in a quiet wooden room, gentle and unhurried"),
    StarterIdea(GlassIcons.Waveform, "Deep focus drift", "Ambient · no drums", "Calm ambient synth pads with distant rain for deep focus"),
)

private val RESEARCH_STARTERS = listOf(
    "Compare solid-state vs lithium EV batteries" to "Compare solid-state vs lithium-ion EV batteries in 2026",
    "Best compact e-readers for PDFs" to "Best compact e-readers for reading PDFs and long articles",
    "How sleep debt affects memory over a week" to "How sleep debt affects reaction time and memory over a week",
)

private val CardShape = RoundedCornerShape(28.dp)

@Composable
fun ModeChip(
    mode: ComposerMode,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(NovaColors.surfaceContainerHigh)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            mode.icon,
            contentDescription = null,
            tint = NovaColors.accent,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            mode.label,
            style = NovaType.labelLg,
            color = NovaColors.onSurface,
        )
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClear)
                .semantics { contentDescription = "Clear ${mode.label} mode" },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                Icon(
                    GlassIcons.Close,
                    contentDescription = null,
                    tint = NovaColors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
fun ComposerModeContent(
    mode: ComposerMode,
    onSelectStarter: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var widgetSize by rememberSaveable { mutableStateOf(WIDGET_SIZES.first()) }
    var videoAspect by rememberSaveable { mutableStateOf(VIDEO_ASPECTS.first()) }
    var videoLength by rememberSaveable { mutableStateOf<String?>(null) }
    var musicStyle by rememberSaveable { mutableStateOf(MUSIC_STYLES.first()) }

    when (mode) {
        ComposerMode.WIDGET -> IdeasModeBody(
            chipsDescription = "Widget size",
            optionGroups = listOf(OptionGroup(WIDGET_SIZES, widgetSize) { widgetSize = it }),
            sectionLabel = "Start from an idea",
            modifier = modifier,
        ) {
            WidgetIdeasGrid(WIDGET_IDEAS, onSelectStarter)
        }
        ComposerMode.VIDEO -> IdeasModeBody(
            chipsDescription = "Video format",
            optionGroups = listOf(
                OptionGroup(VIDEO_ASPECTS, videoAspect) { videoAspect = it },
                OptionGroup(VIDEO_LENGTHS, videoLength) { videoLength = it },
            ),
            sectionLabel = "Try a scene",
            modifier = modifier,
        ) {
            StarterIdeasList(VIDEO_IDEAS, onSelectStarter)
        }
        ComposerMode.MUSIC -> IdeasModeBody(
            chipsDescription = "Music style",
            optionGroups = listOf(OptionGroup(MUSIC_STYLES, musicStyle) { musicStyle = it }),
            sectionLabel = "Start with a mood",
            modifier = modifier,
        ) {
            StarterIdeasList(MUSIC_IDEAS, onSelectStarter)
        }
        ComposerMode.RESEARCH -> DeepResearchBody(
            onSelectStarter = onSelectStarter,
            modifier = modifier,
        )
    }
}

@Composable
private fun IdeasModeBody(
    chipsDescription: String,
    optionGroups: List<OptionGroup>,
    sectionLabel: String,
    modifier: Modifier = Modifier,
    ideas: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .semantics { contentDescription = chipsDescription },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (group in optionGroups) {
                Row(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (option in group.options) {
                        OptionChip(
                            label = option,
                            selected = option == group.selected,
                            onClick = { group.onSelect(option) },
                        )
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                sectionLabel,
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
            )
            ideas()
        }
    }
}

@Composable
private fun OptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(if (selected) NovaColors.onSurface else NovaColors.surfaceContainer)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = NovaType.labelLg,
            color = if (selected) NovaColors.surface else NovaColors.onSurface,
            maxLines = 1,
        )
    }
}

@Composable
private fun WidgetIdeasGrid(
    ideas: List<StarterIdea>,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        for (row in ideas.chunked(2)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                for (idea in row) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .defaultMinSize(minHeight = 132.dp)
                            .clip(CardShape)
                            .background(NovaColors.surfaceContainer)
                            .clickable(role = Role.Button) { onSelect(idea.prompt) }
                            .padding(16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Icon(
                            idea.icon,
                            contentDescription = null,
                            tint = NovaColors.accent,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.height(16.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                idea.title,
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                            )
                            Text(
                                idea.subtitle,
                                style = NovaType.labelSm,
                                color = NovaColors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StarterIdeasList(
    ideas: List<StarterIdea>,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (idea in ideas) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(CardShape)
                    .background(NovaColors.surfaceContainer)
                    .clickable(role = Role.Button) { onSelect(idea.prompt) }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Icon(
                    idea.icon,
                    contentDescription = null,
                    tint = NovaColors.accent,
                    modifier = Modifier.size(20.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        idea.title,
                        style = NovaType.bodyMd,
                        color = NovaColors.onSurface,
                    )
                    Text(
                        idea.subtitle,
                        style = NovaType.labelSm,
                        color = NovaColors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeepResearchBody(
    onSelectStarter: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "What should I research?",
                style = NovaType.headlineLg,
                color = NovaColors.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "I'll build a plan, read sources, and write a full report.",
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, prompt) in RESEARCH_STARTERS) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(CardShape)
                        .background(NovaColors.surfaceContainer)
                        .clickable(role = Role.Button) { onSelectStarter(prompt) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        label,
                        style = NovaType.bodyMd,
                        color = NovaColors.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        GlassIcons.NorthWest,
                        contentDescription = null,
                        tint = NovaColors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
