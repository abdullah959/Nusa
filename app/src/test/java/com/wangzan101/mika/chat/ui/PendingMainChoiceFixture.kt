package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.settings.ModelChoice

/** Seed legacy draft metadata without exposing another model selector in chat. */
internal fun ChatViewModel.seedPendingMainChoice(choice: ModelChoice) {
    store.setPendingMainChoice(ui.value.conversationId, choice)
    refreshMainModel()
}
