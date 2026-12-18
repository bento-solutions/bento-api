package com.bento.crm.ai;

import java.util.UUID;

/**
 * Whether an organization may still spend on AI this month. Asked before work that costs money
 * and that anyone signed in can start, such as transcribing a picture or a scanned PDF.
 */
public interface AiBudget {

    boolean allows(UUID organizationId);
}
