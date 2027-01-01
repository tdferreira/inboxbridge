package dev.inboxbridge.service.mail;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.service.polling.SourcePollingStateService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import jakarta.mail.MessagingException;

/** One login at a time per account, shared by IDLE folders, probes and polling. */
@ApplicationScoped
public class SourceLoginGuard {
    private record Key(String id, Long owner) {}
    private static final class Slot {
        int refusals;
        Instant next = Instant.MIN;
    }
    private final ConcurrentHashMap<Key, Slot> slots = new ConcurrentHashMap<>();

    @Inject
    SourcePollingStateService state;

    @FunctionalInterface
    interface Login {
        void run() throws MessagingException;
    }

    static final class Paused extends IllegalStateException {
        final Duration remaining;
        Paused(Duration remaining) {
            super("Source login temporarily paused");
            this.remaining = remaining;
        }
    }

    void changed(@Observes(during = TransactionPhase.AFTER_SUCCESS) SourceMailboxConfigurationChanged change) {
        slots.keySet().removeIf(key -> key.id().equals(change.sourceId()));
    }

    public void credentialsChanged(String sourceId, Long owner) {
        slots.remove(new Key(sourceId, owner));
    }

    Instant now() {
        return Instant.now();
    }

    void connect(RuntimeEmailAccount source, Login login) throws MessagingException {
        Key key = new Key(source.id(), source.ownerUserId());
        Slot slot = slots.computeIfAbsent(key, ignored -> new Slot());
        synchronized (slot) {
            if (slots.get(key) != slot || Thread.currentThread().isInterrupted()) {
                throw new MessagingException("Login cancelled");
            }
            Instant now = now();
            Instant deadline = state == null ? slot.next : state.viewForSource(source.id())
                    .map(view -> view.cooldownUntil()).filter(slot.next::isBefore).orElse(slot.next);
            if (deadline.isAfter(now)) throw new Paused(Duration.between(now, deadline));
            try {
                login.run();
                slot.refusals = 0;
                slot.next = Instant.MIN;
            } catch (MessagingException | RuntimeException error) {
                var delay = ImapIdleWatchService.pauseAfterRefusal(error, slot.refusals + 1);
                if (delay.isPresent()) {
                    slot.refusals = Math.min(32, slot.refusals + 1);
                    slot.next = now().plus(delay.get());
                }
                throw error;
            }
        }
    }
}
