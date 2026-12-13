package com.bento.crm.assistant.voice;

import com.bento.crm.ai.AiBudget;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** The organization's AI budget is the assistant's monthly budget: what is spent on reading documents counts too. */
@Component
@RequiredArgsConstructor
class VoiceAiBudget implements AiBudget {

    private final VoiceAssistantStore store;

    @Override
    public boolean allows(UUID organizationId) {
        return store.spentThisMonth(organizationId).compareTo(store.settings(organizationId).monthlyBudgetUsd()) < 0;
    }
}
