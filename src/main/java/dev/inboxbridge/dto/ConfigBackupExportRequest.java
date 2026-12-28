package dev.inboxbridge.dto;

public record ConfigBackupExportRequest(
        String publicKeyPem,
        Boolean riskAcknowledged,
        String keyAlgorithm) {

    public ConfigBackupExportRequest(String publicKeyPem, Boolean riskAcknowledged) {
        this(publicKeyPem, riskAcknowledged, null);
    }
}
