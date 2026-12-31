package dev.inboxbridge.service.polling;

import dev.inboxbridge.service.mail.SourceMailboxConfigurationChanged;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;

/**
 * Clears the download attempts of a changed or deleted mailbox. This is a separate class because every subclass of a
 * class with an observer becomes a bean, including the test doubles of {@link SourcePollingStateService}.
 */
@ApplicationScoped
class UnreadableMessageCleanup {

    private final SourcePollingStateService sourcePollingStateService;

    UnreadableMessageCleanup(SourcePollingStateService sourcePollingStateService) {
        this.sourcePollingStateService = sourcePollingStateService;
    }

    void onMailboxChanged(@Observes(during = TransactionPhase.AFTER_SUCCESS) SourceMailboxConfigurationChanged change) {
        if (change.sourceId() != null) {
            sourcePollingStateService.forgetUnreadable(change.sourceId());
        }
    }
}
