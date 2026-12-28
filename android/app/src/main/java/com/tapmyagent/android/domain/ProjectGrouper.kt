package com.tapmyagent.android.domain

fun projectName(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty()) return path
    val separatorIndex = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return trimmed.substring(separatorIndex + 1)
}

fun ThreadSummary.effectiveRecency(): Long = recencyAt ?: updatedAt

