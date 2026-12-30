@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.PlanStepStatus
import com.tapmyagent.android.domain.ActiveTurnPlan
import com.tapmyagent.android.domain.TurnPlanStep
import kotlin.math.max
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

private const val PLAN_STEP_PROGRESS_FADE_DURATION_MILLIS = 150

@Composable
internal fun ActivePlanCard(plan: ActiveTurnPlan) {
    val currentStepNumber = activePlanStepNumber(plan.steps)
    val progressLabel = "$currentStepNumber/${plan.steps.size}"
    val summary = plan.steps.firstOrNull { it.status == PlanStepStatus.IN_PROGRESS }?.text
        ?: plan.steps.firstOrNull { it.status == PlanStepStatus.PENDING }?.text
        ?: "计划步骤已完成"
    var expanded by remember { mutableStateOf(false) }
    val expansionTarget = expanded
    val expansionPhase = rememberContentExpansionPhase(expansionTarget)
    val bodyAlpha by animateFloatAsState(
        targetValue = if (expansionPhase.bodyVisible) 1f else 0f,
        animationSpec = tween(EXPANDABLE_CONTENT_FADE_DURATION_MILLIS),
        label = "工作计划内容透明度",
    )
    val arrowRotation by animateFloatAsState(
        targetValue = if (expansionTarget) 180f else 0f,
        animationSpec = tween(EXPANDABLE_CONTENT_FADE_DURATION_MILLIS),
        label = "工作计划展开箭头",
    )

    Surface(
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.animateContentSize(
                animationSpec = tween(EXPANDABLE_CONTENT_SIZE_ANIMATION_DURATION_MILLIS),
            ),
        ) {
            Row(
                modifier = Modifier
                    .then(if (expansionPhase.bodyIncluded) Modifier.fillMaxWidth() else Modifier)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .semantics {
                        stateDescription = if (expansionTarget) "已展开" else "已收起"
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = 24.dp)
                        .clearAndSetSemantics {
                            contentDescription = "第 $currentStepNumber 步，共 ${plan.steps.size} 步"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Crossfade(
                        targetState = progressLabel,
                        animationSpec = tween(PLAN_STEP_PROGRESS_FADE_DURATION_MILLIS),
                        label = "工作计划步骤进度",
                    ) { visibleProgress ->
                        Text(
                            text = visibleProgress,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = summary,
                    modifier = Modifier.widthIn(max = 400.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).rotate(arrowRotation),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expansionPhase.bodyIncluded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                        .graphicsLayer { alpha = bodyAlpha },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    plan.explanation?.takeIf(String::isNotBlank)?.let { explanation ->
                        Text(
                            text = explanation,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    plan.steps.forEach { step ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                        ) {
                            val (icon, description) = when (step.status) {
                                PlanStepStatus.COMPLETED -> Icons.Rounded.Check to "已完成"
                                PlanStepStatus.IN_PROGRESS -> Icons.Rounded.HourglassTop to "进行中"
                                PlanStepStatus.PENDING -> Icons.Rounded.RadioButtonUnchecked to "待处理"
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = description,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = step.text,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun activePlanStepNumber(steps: List<TurnPlanStep>): Int {
    require(steps.isNotEmpty())
    val currentStepIndex = steps.indexOfFirst { it.status == PlanStepStatus.IN_PROGRESS }
        .takeIf { it >= 0 }
        ?: steps.indexOfFirst { it.status == PlanStepStatus.PENDING }.takeIf { it >= 0 }
        ?: steps.lastIndex
    return currentStepIndex + 1
}
