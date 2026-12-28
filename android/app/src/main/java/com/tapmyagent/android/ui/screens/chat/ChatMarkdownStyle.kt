package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownPadding
import com.tapmyagent.android.ui.theme.AppTypography
import com.tapmyagent.android.ui.theme.statusColors

internal val ChatBodyStyle = AppTypography.bodyLarge.copy(
    fontSize = 15.sp,
    lineHeight = 23.sp,
    lineBreak = LineBreak.Paragraph,
    letterSpacing = 0.sp,
)

private val ChatCodeStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 19.sp,
    letterSpacing = 0.sp,
)

private fun heading(size: Int) = ChatBodyStyle.copy(
    fontSize = size.sp,
    lineHeight = (size + 7).sp,
    fontWeight = FontWeight.SemiBold,
    lineBreak = LineBreak.Heading,
)

@Composable
internal fun chatMarkdownTypography() = markdownTypography(
    h1 = heading(20),
    h2 = heading(18),
    h3 = heading(17),
    h4 = heading(16),
    h5 = heading(15),
    h6 = heading(14),
    text = ChatBodyStyle,
    paragraph = ChatBodyStyle,
    ordered = ChatBodyStyle,
    bullet = ChatBodyStyle,
    list = ChatBodyStyle,
    quote = AppTypography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
    table = AppTypography.bodyMedium.copy(lineBreak = LineBreak.Heading),
    code = ChatCodeStyle,
    inlineCode = ChatCodeStyle,
    textLink = TextLinkStyles(
        style = SpanStyle(color = MaterialTheme.statusColors.info, textDecoration = TextDecoration.Underline),
    ),
)

@Composable
internal fun chatMarkdownColors() = markdownColor(
    text = MaterialTheme.colorScheme.onSurface,
    codeBackground = MaterialTheme.colorScheme.surfaceContainerLow,
    inlineCodeBackground = MaterialTheme.colorScheme.surfaceContainer,
    dividerColor = MaterialTheme.colorScheme.outlineVariant,
)

@Composable
internal fun chatMarkdownPadding() = markdownPadding(
    block = 3.dp,
    list = 2.dp,
    listItemTop = 1.dp,
    listItemBottom = 1.dp,
    codeBlock = PaddingValues(horizontal = 10.dp, vertical = 7.dp),
    blockQuote = PaddingValues(start = 12.dp, top = 2.dp, bottom = 2.dp),
    blockQuoteText = PaddingValues(0.dp),
    blockQuoteBar = PaddingValues.Absolute(left = 1.dp),
)

@Composable
internal fun chatMarkdownDimens() = markdownDimens(
    dividerThickness = 1.dp,
    codeBackgroundCornerSize = 9.dp,
    blockQuoteThickness = 2.dp,
)
