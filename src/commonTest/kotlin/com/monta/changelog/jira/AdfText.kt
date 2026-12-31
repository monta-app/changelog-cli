package com.monta.changelog.jira

internal fun AdfNode.flatText(): String = (text ?: "") + (content?.joinToString("") { it.flatText() } ?: "")
