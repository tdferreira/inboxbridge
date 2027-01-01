package dev.inboxbridge.persistence;

import java.time.Instant;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "source_mail_pending")
public class PendingMail extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "source_id", nullable = false, length = 120)
    public String sourceId;
    @Column(name = "mailbox_scope", nullable = false, length = 128)
    public String mailboxScope;
    @Column(name = "folder_name", nullable = false)
    public String folderName;
    @Column(nullable = false)
    public long generation;
    @Column(name = "item_key", nullable = false)
    public String itemKey;
    @Column(nullable = false)
    public int attempts;
    @Column(name = "retry_at", nullable = false)
    public Instant retryAt;
}
