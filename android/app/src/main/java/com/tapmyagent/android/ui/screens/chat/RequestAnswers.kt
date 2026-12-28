package com.tapmyagent.android.ui.screens.chat

import com.tapmyagent.android.domain.UserQuestion

internal fun allQuestionsAnswered(
    questions: List<UserQuestion>,
    answers: Map<String, List<String>>,
): Boolean = questions.all { question -> answers[question.id].orEmpty().any(String::isNotBlank) }
