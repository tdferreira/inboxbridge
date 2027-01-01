package dev.inboxbridge.service.user;

import java.time.Instant;
import java.util.Locale;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.dto.AdminPollEventSummary;
import dev.inboxbridge.dto.DestinationMailboxFolderOptionsView;
import dev.inboxbridge.dto.EmailAccountConnectionTestResult;
import dev.inboxbridge.dto.UpdateUserEmailAccountRequest;
import dev.inboxbridge.dto.UserEmailAccountView;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourceFetchMode;
import dev.inboxbridge.domain.SourceFolderLabelMappings;
import dev.inboxbridge.domain.SourcePostPollAction;
import dev.inboxbridge.domain.SourcePostPollSettings;
import dev.inboxbridge.domain.SourceSpamJunkStrategy;
import dev.inboxbridge.persistence.AppUser;
import dev.inboxbridge.persistence.AppUserRepository;
import dev.inboxbridge.persistence.ImportedMessageRepository;
import dev.inboxbridge.persistence.UserEmailAccount;
import dev.inboxbridge.persistence.UserEmailAccountRepository;
import dev.inboxbridge.persistence.UserGmailConfigRepository;
import dev.inboxbridge.service.mail.EnvSourceService;
import dev.inboxbridge.service.security.SecretEncryptionService;
import dev.inboxbridge.service.destination.MailboxConflictService;
import dev.inboxbridge.service.mail.SourceDiagnosticsService;
import dev.inboxbridge.service.mail.SourceMailboxConfigurationChanged;
import dev.inboxbridge.service.mail.SourceTransportSecurityService;
import dev.inboxbridge.service.mail.MailSourceClient;
import dev.inboxbridge.service.oauth.OAuthCredentialService;
import dev.inboxbridge.service.oauth.SourceGrant;
import dev.inboxbridge.service.polling.PollingSettingsService;
import dev.inboxbridge.service.polling.SourcePollEventService;
import dev.inboxbridge.service.polling.SourcePollingSettingsService;
import dev.inboxbridge.service.polling.SourcePollingStateService;
import dev.inboxbridge.domain.MailDestinationTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

@ApplicationScoped
public class UserEmailAccountService {

    private static final String REVOKED_GMAIL_ACCESS_MESSAGE =
            "The linked Gmail account no longer grants InboxBridge access. The saved Gmail OAuth link was cleared. Reconnect it from My Destination Mailbox.";
    private static final String DUPLICATE_SOURCE_MAILBOX_MESSAGE =
            "A source mailbox with the same server and credentials already exists.";

    @Inject
    UserEmailAccountRepository repository;

    @Inject
    dev.inboxbridge.service.polling.MailRecoveryService recovery;
    @Inject
    dev.inboxbridge.persistence.SourcePollEventRepository events;
    @Inject
    dev.inboxbridge.persistence.SourcePollingStateRepository states;
    @Inject
    dev.inboxbridge.persistence.SourcePollingSettingRepository overrides;

    @Inject
    dev.inboxbridge.service.mail.SourceLoginGuard loginGuard;

    // A worker can outlive a configuration change. Read the current grant inside a short
    // transaction and never fall back to a refresh token from a stale runtime snapshot.
    @Transactional
    public UserEmailAccount checkedSource(RuntimeEmailAccount source) {
        UserEmailAccount saved = repository.findByEmailAccountId(source.id()).orElse(null);
        SourceGrant.requireOwner(source, saved);
        return saved;
    }

    @Transactional
    public String currentGoogleSource(String subject) {
        UserEmailAccount saved = repository.findById(Long.valueOf(subject.split(":", 3)[1]));
        if (saved == null || saved.oauthProvider != InboxBridgeConfig.OAuthProvider.GOOGLE
                || saved.authMethod != InboxBridgeConfig.AuthMethod.OAUTH2 || !SourceGrant.subject(saved).equals(subject)) {
            throw new IllegalArgumentException("OAuth source changed. Start authorization again.");
        }
        return saved.emailAccountId;
    }

    private void resetRunHistory(String id) {
        List<String> ids = List.of(id);
        if (events != null) events.deleteBySourceIds(ids);
        // The POP3 cursor lives on the run-state row. Remove operational history
        // without losing destination-scoped checkpoints for the original mailbox.
        if (states != null) states.findBySourceId(id).ifPresent(state -> {
            state.lastFailureAt = null;
            state.lastFailureReason = null;
            state.lastSuccessAt = null;
            state.cooldownUntil = null;
            state.nextPollAt = null;
            state.consecutiveFailures = 0;
            state.updatedAt = Instant.now();
        });
        if (oAuthCredentialService.secureStorageConfigured()) {
            oAuthCredentialService.deleteLegacySourceCredentials(id);
        }
        if (overrides != null) overrides.deleteBySourceIds(ids);
    }

    private void checkSourceId(String id, UserEmailAccount existing) {
        if (id.length() > 120 || id.startsWith("destination-microsoft:")
                || repository.findByEmailAccountId(id).filter(other -> existing == null
                        || !other.id.equals(existing.id)).isPresent()
                || envSourceService.configuredSources().stream().anyMatch(entry -> entry.source().id().equals(id))) {
            throw new IllegalArgumentException("Mail fetcher ID already exists");
        }
    }

    @Inject
    UserGmailConfigRepository userGmailConfigRepository;

    @Inject
    SecretEncryptionService secretEncryptionService;

    @Inject
    ImportedMessageRepository importedMessageRepository;

    @Inject
    SourcePollEventService sourcePollEventService;

    @Inject
    UserPollingSettingsService userPollingSettingsService;

    @Inject
    SourcePollingSettingsService sourcePollingSettingsService;

    @Inject
    SourcePollingStateService sourcePollingStateService;

    @Inject
    OAuthCredentialService oAuthCredentialService;

    @Inject
    EnvSourceService envSourceService;

    @Inject
    MailSourceClient mailSourceClient;

    @Inject
    MailboxConflictService mailboxConflictService;

    @Inject
    Event<SourceMailboxConfigurationChanged> sourceMailboxConfigurationChangedEvent;

    @Inject
    AppUserRepository appUserRepository;

    @Inject
    UserMailDestinationConfigService userMailDestinationConfigService;

    @Inject
    SourceDiagnosticsService sourceDiagnosticsService;

    @Inject
    SourceTransportSecurityService sourceTransportSecurityService;

    public List<UserEmailAccountView> listForUser(Long userId) {
        Map<String, ImportStats> importStatsBySource = importStatsBySource();
        List<UserEmailAccount> emailAccounts = repository.listByUserId(userId);
        String ownerUsername = appUserRepository.findByIdOptional(userId)
                .map(user -> user.username)
                .orElse(null);
        Optional<MailDestinationTarget> destinationTarget = ownerUsername == null
                ? Optional.empty()
                : userMailDestinationConfigService.resolveForUser(userId, ownerUsername);
        Map<String, dev.inboxbridge.dto.SourcePollingStateView> pollingStateBySource = sourcePollingStateService.viewBySourceIds(
                emailAccounts.stream()
                        .map(emailAccount -> emailAccount.emailAccountId)
                        .toList());
        Map<String, dev.inboxbridge.dto.SourceDiagnosticsView> diagnosticsBySource = sourceDiagnosticsService.viewByRuntimeAccounts(
                emailAccounts.stream()
                        .map(emailAccount -> runtimeAccountForView(emailAccount, ownerUsername, destinationTarget.orElse(null)))
                        .toList());
        return emailAccounts.stream()
                .map(emailAccount -> toView(
                        emailAccount,
                        importStatsBySource.getOrDefault(emailAccount.emailAccountId, ImportStats.EMPTY),
                        pollingStateBySource.get(emailAccount.emailAccountId),
                        ownerUsername,
                        destinationTarget.orElse(null),
                        diagnosticsBySource.get(emailAccount.emailAccountId)))
                .toList();
    }

    public List<UserEmailAccount> listEnabledBridges() {
        return repository.list("enabled", true);
    }

    @Transactional
    public Optional<UserEmailAccount> findByEmailAccountId(String emailAccountId) {
        return repository.findByEmailAccountId(emailAccountId);
    }

    public EmailAccountConnectionTestResult testConnection(AppUser user, UpdateUserEmailAccountRequest request) {
        RuntimeEmailAccount candidate = preview(user, request);
        Integer recommendedTlsPort = sourceTransportSecurityService
                .detectRecommendedTlsPort(candidate.protocol(), candidate.host(), candidate.port())
                .orElse(null);
        SourceTransportSecurityService.TlsUpgrade tlsUpgrade = !candidate.tls() && recommendedTlsPort != null
                ? new SourceTransportSecurityService.TlsUpgrade(
                        recommendedTlsPort,
                        new RuntimeEmailAccount(
                                candidate.id(),
                                candidate.ownerKind(),
                                candidate.ownerUserId(),
                                candidate.ownerUsername(),
                                candidate.enabled(),
                                candidate.protocol(),
                                candidate.host(),
                                recommendedTlsPort,
                                true,
                                candidate.authMethod(),
                                candidate.oauthProvider(),
                                candidate.username(),
                                candidate.password(),
                                candidate.oauthRefreshToken(),
                                candidate.folder(),
                                candidate.unreadOnly(),
                                candidate.fetchMode(),
                                candidate.customLabel(),
                                candidate.folderLabelMappings(),
                                candidate.spamJunkStrategy(),
                                candidate.spamJunkSourceFolder(),
                                candidate.postPollSettings(),
                                candidate.destination()))
                : null;
        RuntimeEmailAccount effectiveCandidate = tlsUpgrade == null ? candidate : tlsUpgrade.upgradedAccount();
        EmailAccountConnectionTestResult result = mailSourceClient.testConnection(effectiveCandidate);
        return new EmailAccountConnectionTestResult(
                result.success(),
                tlsUpgrade == null
                        ? result.message()
                        : "Connection test succeeded over TLS. InboxBridge verified a secure "
                                + candidate.protocol().name() + " endpoint on port " + tlsUpgrade.securePort()
                                + " and switched this source to TLS automatically.",
                result.protocol(),
                result.host(),
                result.port(),
                result.tls(),
                result.authMethod(),
                result.oauthProvider(),
                result.authenticated(),
                result.folder(),
                result.folderAccessible(),
                result.unreadFilterRequested(),
                result.unreadFilterSupported(),
                result.unreadFilterValidated(),
                result.visibleMessageCount(),
                result.unreadMessageCount(),
                result.sampleMessageAvailable(),
                result.sampleMessageMaterialized(),
                result.forwardedMarkerSupported(),
                recommendedTlsPort != null,
                recommendedTlsPort != null,
                recommendedTlsPort,
                tlsUpgrade == null
                        ? result.transportSecurityWarning()
                        : "Connection test succeeded over TLS. InboxBridge verified a secure "
                                + candidate.protocol().name() + " endpoint on port " + tlsUpgrade.securePort()
                                + " and switched this source to TLS automatically.");
    }

    public DestinationMailboxFolderOptionsView listFolders(AppUser user, UpdateUserEmailAccountRequest request) {
        RuntimeEmailAccount candidate = preview(user, request);
        RuntimeEmailAccount effectiveCandidate = sourceTransportSecurityService
                .detectRecommendedUpgrade(candidate)
                .map(SourceTransportSecurityService.TlsUpgrade::upgradedAccount)
                .orElse(candidate);
        if (effectiveCandidate.protocol() != InboxBridgeConfig.Protocol.IMAP) {
            return new DestinationMailboxFolderOptionsView(List.of());
        }
        return new DestinationMailboxFolderOptionsView(mailSourceClient.listFolders(effectiveCandidate));
    }

    public RuntimeEmailAccount preview(AppUser user, UpdateUserEmailAccountRequest request) {
        String emailAccountId = requireNonBlank(request.emailAccountId(), "Mail fetcher ID");
        UserEmailAccount existing = resolveExistingBridge(user, request);
        checkSourceId(emailAccountId, existing);
        InboxBridgeConfig.Protocol protocol = parseProtocol(request.protocol());
        String host = requireNonBlank(request.host(), "Host");
        InboxBridgeConfig.AuthMethod authMethod = parseAuthMethod(request.authMethod());
        InboxBridgeConfig.OAuthProvider oauthProvider = parseOAuthProvider(request.oauthProvider());
        if (requiresMicrosoftOAuth(host)) {
            authMethod = InboxBridgeConfig.AuthMethod.OAUTH2;
            oauthProvider = InboxBridgeConfig.OAuthProvider.MICROSOFT;
        }
        RuntimeEmailAccount candidate = new RuntimeEmailAccount(
                emailAccountId,
                "USER",
                user.id,
                user.username,
                request.enabled() == null || request.enabled(),
                protocol,
                host,
                request.port() == null ? defaultPort(protocol) : request.port(),
                request.tls() == null || request.tls(),
                authMethod,
                oauthProvider,
                requireNonBlank(request.username(), "Username"),
                resolvePassword(existing, authMethod, request.password()),
                resolveRefreshToken(existing, authMethod, oauthProvider, request.oauthRefreshToken()),
                Optional.ofNullable(blankToNull(request.folder())),
                request.unreadOnly() != null && request.unreadOnly(),
                resolveFetchMode(protocol, request.fetchMode()),
                Optional.ofNullable(blankToNull(request.customLabel())),
                Optional.ofNullable(blankToNull(request.folderLabelMappings())),
                parseSpamJunkStrategy(protocol, request.spamJunkStrategy(), request.spamJunkSourceFolder()),
                Optional.ofNullable(blankToNull(request.spamJunkSourceFolder())),
                resolvePostPollSettings(protocol, request.markReadAfterPoll(), request.postPollAction(), request.postPollTargetFolder()),
                null);
        if (candidate.authMethod() == InboxBridgeConfig.AuthMethod.OAUTH2) {
            SourceGrant.requireEndpoint(candidate.oauthProvider(), candidate.protocol(), candidate.host(), candidate.port(), candidate.tls());
        }
        validateSpamJunkSettings(candidate);
        SourceFolderLabelMappings.parse(candidate.folderLabelMappings());
        if (candidate.enabled() && mailboxConflictService.conflictsWithCurrentDestination(user.id, candidate)) {
            throw new IllegalArgumentException(MailboxConflictService.SOURCE_DESTINATION_CONFLICT_MESSAGE);
        }
        if (authMethod == InboxBridgeConfig.AuthMethod.OAUTH2) {
            SourceGrant.requireOwner(candidate, existing);
        }
        return candidate;
    }

    @Transactional
    public UserEmailAccountView upsert(AppUser user, UpdateUserEmailAccountRequest request) {
        if (!secretEncryptionService.isConfigured()) {
            throw new IllegalStateException("Secure secret storage must be configured before storing user email account secrets in the database.");
        }
        String emailAccountId = requireNonBlank(request.emailAccountId(), "Mail fetcher ID");
        UserEmailAccount existing = resolveExistingBridge(user, request);
        checkSourceId(emailAccountId, existing);
        UserEmailAccount emailAccount = existing == null ? new UserEmailAccount() : existing;
        String previousId = existing == null ? null : existing.emailAccountId;
        String oldSubject = existing == null ? null : SourceGrant.subject(existing);
        boolean isNew = emailAccount.id == null;
        String host = requireNonBlank(request.host(), "Host");
        InboxBridgeConfig.AuthMethod authMethod = parseAuthMethod(request.authMethod());
        InboxBridgeConfig.OAuthProvider oauthProvider = parseOAuthProvider(request.oauthProvider());
        if (requiresMicrosoftOAuth(host)) {
            authMethod = InboxBridgeConfig.AuthMethod.OAUTH2;
            oauthProvider = InboxBridgeConfig.OAuthProvider.MICROSOFT;
        }
        boolean requestedEnabled = request.enabled() == null || request.enabled();
        // Decrypt before mutating the ID used as authenticated encryption context.
        String password = authMethod == InboxBridgeConfig.AuthMethod.PASSWORD
                ? resolvePassword(existing, authMethod, request.password()) : "";
        boolean sameGrant = existing != null && existing.authMethod == authMethod && existing.oauthProvider == oauthProvider
                && host.equals(existing.host) && existing.username.equals(requireNonBlank(request.username(), "Username"))
                && existing.protocol == parseProtocol(request.protocol())
                && existing.port == (request.port() == null ? defaultPort(existing.protocol) : request.port())
                && existing.tls == (request.tls() == null || request.tls());
        String persistedRefreshToken = resolvePersistableRefreshToken(sameGrant ? existing : null,
                authMethod, oauthProvider, request.oauthRefreshToken());
        boolean replaceToken = blankToNull(request.oauthRefreshToken()) != null;
        boolean inlineToken = replaceToken || (sameGrant && existing.oauthRefreshTokenCiphertext != null);
        boolean oauthConnectionPending = authMethod == InboxBridgeConfig.AuthMethod.OAUTH2
                && oauthProvider != InboxBridgeConfig.OAuthProvider.NONE
                && persistedRefreshToken.isBlank();
        emailAccount.userId = user.id;
        emailAccount.emailAccountId = emailAccountId;
        emailAccount.enabled = requestedEnabled && !oauthConnectionPending;
        emailAccount.enableAfterOauthConnect = requestedEnabled && oauthConnectionPending;
        emailAccount.protocol = parseProtocol(request.protocol());
        emailAccount.host = host;
        emailAccount.port = request.port() == null ? defaultPort(emailAccount.protocol) : request.port();
        emailAccount.tls = request.tls() == null || request.tls();
        emailAccount.authMethod = authMethod;
        emailAccount.oauthProvider = oauthProvider;
        emailAccount.username = requireNonBlank(request.username(), "Username");
        emailAccount.folderName = blankToNull(request.folder());
        emailAccount.unreadOnly = request.unreadOnly() != null && request.unreadOnly();
        emailAccount.fetchMode = resolveFetchMode(emailAccount.protocol, request.fetchMode());
        emailAccount.customLabel = blankToNull(request.customLabel());
        emailAccount.folderLabelMappings = blankToNull(request.folderLabelMappings());
        emailAccount.spamJunkStrategy = parseSpamJunkStrategy(
                emailAccount.protocol,
                request.spamJunkStrategy(),
                request.spamJunkSourceFolder());
        emailAccount.spamJunkSourceFolder = blankToNull(request.spamJunkSourceFolder());
        SourcePostPollSettings postPollSettings = resolvePostPollSettings(
                emailAccount.protocol,
                request.markReadAfterPoll(),
                request.postPollAction(),
                request.postPollTargetFolder());
        emailAccount.markReadAfterPoll = postPollSettings.markAsRead();
        emailAccount.postPollAction = postPollSettings.action();
        emailAccount.postPollTargetFolder = postPollSettings.targetFolder().orElse(null);
        emailAccount.updatedAt = Instant.now();
        if (isNew) {
            emailAccount.createdAt = emailAccount.updatedAt;
        }

        RuntimeEmailAccount candidate = new RuntimeEmailAccount(
                emailAccount.emailAccountId,
                "USER",
                user.id,
                user.username,
                emailAccount.enabled,
                emailAccount.protocol,
                emailAccount.host,
                emailAccount.port,
                emailAccount.tls,
                emailAccount.authMethod,
                emailAccount.oauthProvider,
                emailAccount.username,
                password,
                persistedRefreshToken,
                Optional.ofNullable(blankToNull(request.folder())),
                emailAccount.unreadOnly,
                emailAccount.fetchMode,
                Optional.ofNullable(emailAccount.customLabel),
                Optional.ofNullable(emailAccount.folderLabelMappings),
                storedSpamJunkStrategy(emailAccount),
                Optional.ofNullable(emailAccount.spamJunkSourceFolder),
                postPollSettings,
                null);
        if (candidate.authMethod() == InboxBridgeConfig.AuthMethod.OAUTH2) {
            SourceGrant.requireEndpoint(candidate.oauthProvider(), candidate.protocol(), candidate.host(), candidate.port(), candidate.tls());
        }
        validateSpamJunkSettings(candidate);
        SourceFolderLabelMappings.parse(candidate.folderLabelMappings());
        enforceUniqueSourceMailbox(user.id, emailAccount, candidate);
        enforceSourceTransportSecurity(candidate);
        if (candidate.enabled() && mailboxConflictService.conflictsWithCurrentDestination(user.id, candidate)) {
            throw new IllegalArgumentException(MailboxConflictService.SOURCE_DESTINATION_CONFLICT_MESSAGE);
        }

        if (isNew || !emailAccountId.equals(previousId)) {
            resetRunHistory(emailAccountId);
            if (recovery != null) {
                recovery.remove(emailAccountId);
                if (!isNew) recovery.rename(previousId, emailAccountId);
            }
            if (!isNew) {
                resetRunHistory(previousId);
                notifySourceMailboxConfigurationChanged(previousId);
            }
        }
        if (!isNew && (!sameGrant || replaceToken) && oAuthCredentialService.secureStorageConfigured()) {
            oAuthCredentialService.deleteMicrosoftCredential(oldSubject);
            oAuthCredentialService.deleteGoogleCredential(oldSubject);
        }
        if (!isNew && states != null && (replaceToken || blankToNull(request.password()) != null)) {
            resetCooldown(emailAccountId);
        }
        emailAccount.passwordCiphertext = emailAccount.passwordNonce = null;
        emailAccount.oauthRefreshTokenCiphertext = emailAccount.oauthRefreshTokenNonce = null;
        if (!password.isBlank()) {
            SecretEncryptionService.EncryptedValue encrypted = secretEncryptionService.encrypt(
                    password,
                    "user-bridge:" + user.id + ":" + emailAccount.emailAccountId + ":password");
            emailAccount.passwordCiphertext = encrypted.ciphertextBase64();
            emailAccount.passwordNonce = encrypted.nonceBase64();
            emailAccount.keyVersion = secretEncryptionService.keyVersion();
        }
        if (inlineToken && !persistedRefreshToken.isBlank()) {
            SecretEncryptionService.EncryptedValue encrypted = secretEncryptionService.encrypt(
                    persistedRefreshToken,
                    "user-bridge:" + user.id + ":" + emailAccount.emailAccountId + ":oauth-refresh-token");
            emailAccount.oauthRefreshTokenCiphertext = encrypted.ciphertextBase64();
            emailAccount.oauthRefreshTokenNonce = encrypted.nonceBase64();
            emailAccount.keyVersion = secretEncryptionService.keyVersion();
        }

        repository.persist(emailAccount);
        notifySourceMailboxConfigurationChanged(emailAccount.emailAccountId);
        MailDestinationTarget destinationTarget = userMailDestinationConfigService.resolveForUser(user.id, user.username).orElse(null);
        return toView(
                emailAccount,
                ImportStats.EMPTY,
                sourcePollEventState(emailAccount.emailAccountId),
                user.username,
                destinationTarget,
                sourceDiagnosticsService.viewByRuntimeAccounts(List.of(runtimeAccountForView(emailAccount, user.username, destinationTarget)))
                        .get(emailAccount.emailAccountId));
    }

    private void resetCooldown(String sourceId) {
        if (states == null) return;
        states.findBySourceId(sourceId).ifPresent(state -> {
            state.consecutiveFailures = 0;
            state.cooldownUntil = null;
            state.nextPollAt = null;
        });
    }

    @Transactional
    public boolean enableAfterSuccessfulOauthConnection(String emailAccountId) {
        UserEmailAccount emailAccount = repository.findByEmailAccountId(emailAccountId).orElse(null);
        if (emailAccount == null || emailAccount.authMethod != InboxBridgeConfig.AuthMethod.OAUTH2) {
            return false;
        }
        resetCooldown(emailAccountId);
        if (loginGuard != null) loginGuard.credentialsChanged(emailAccountId, emailAccount.userId);
        if (!emailAccount.enableAfterOauthConnect) {
            notifySourceMailboxConfigurationChanged(emailAccountId);
            return false;
        }

        RuntimeEmailAccount candidate = new RuntimeEmailAccount(
                emailAccount.emailAccountId,
                "USER",
                emailAccount.userId,
                null,
                true,
                emailAccount.protocol,
                emailAccount.host,
                emailAccount.port,
                emailAccount.tls,
                emailAccount.authMethod,
                emailAccount.oauthProvider,
                emailAccount.username,
                "",
                decryptRefreshToken(emailAccount),
                Optional.ofNullable(emailAccount.folderName),
                emailAccount.unreadOnly,
                emailAccount.fetchMode == null ? SourceFetchMode.POLLING : emailAccount.fetchMode,
                Optional.ofNullable(emailAccount.customLabel),
                Optional.ofNullable(emailAccount.folderLabelMappings),
                storedSpamJunkStrategy(emailAccount),
                Optional.ofNullable(emailAccount.spamJunkSourceFolder),
                storedPostPollSettings(emailAccount),
                null);
        // UI-managed OAuth sources save disabled until a provider grant exists.
        // Flip them on only after the freshly stored credential passes the same
        // mailbox validation path that the dialog uses for explicit tests.
        if (candidate.oauthRefreshToken().isBlank()) {
            return false;
        }
        if (mailboxConflictService.conflictsWithCurrentDestination(emailAccount.userId, candidate)) {
            return false;
        }
        EmailAccountConnectionTestResult validation = mailSourceClient.testConnection(candidate);
        if (!validation.success() || !validation.authenticated() || !validation.folderAccessible()) {
            return false;
        }
        emailAccount.enabled = true;
        emailAccount.enableAfterOauthConnect = false;
        emailAccount.updatedAt = Instant.now();
        repository.persist(emailAccount);
        notifySourceMailboxConfigurationChanged(emailAccount.emailAccountId);
        return true;
    }

    @Transactional
    public void delete(AppUser user, String emailAccountId) {
        UserEmailAccount bridge = repository.findByEmailAccountId(emailAccountId)
                .filter(existing -> existing.userId.equals(user.id))
                .orElseThrow(() -> new IllegalArgumentException("Unknown mail fetcher id"));
        if (oAuthCredentialService.secureStorageConfigured()) {
            oAuthCredentialService.deleteGoogleCredential(SourceGrant.subject(bridge));
            oAuthCredentialService.deleteMicrosoftCredential(SourceGrant.subject(bridge));
        }
        resetRunHistory(emailAccountId);
        if (recovery != null) recovery.remove(emailAccountId);
        repository.delete(bridge);
        notifySourceMailboxConfigurationChanged(emailAccountId);
    }

    public String decryptPassword(UserEmailAccount emailAccount) {
        if (emailAccount.passwordCiphertext == null || emailAccount.passwordNonce == null) {
            return "";
        }
        return secretEncryptionService.decrypt(
                emailAccount.passwordCiphertext,
                emailAccount.passwordNonce,
                emailAccount.keyVersion,
                "user-bridge:" + emailAccount.userId + ":" + emailAccount.emailAccountId + ":password");
    }

    public String decryptRefreshToken(UserEmailAccount emailAccount) {
        if (emailAccount.oauthRefreshTokenCiphertext == null || emailAccount.oauthRefreshTokenNonce == null) {
            return fallbackStoredRefreshToken(emailAccount).orElse("");
        }
        return secretEncryptionService.decrypt(
                emailAccount.oauthRefreshTokenCiphertext,
                emailAccount.oauthRefreshTokenNonce,
                emailAccount.keyVersion,
                "user-bridge:" + emailAccount.userId + ":" + emailAccount.emailAccountId + ":oauth-refresh-token");
    }

    private UserEmailAccountView toView(
            UserEmailAccount emailAccount,
            ImportStats importStats,
            dev.inboxbridge.dto.SourcePollingStateView pollingState,
            String ownerUsername,
            MailDestinationTarget destinationTarget,
            dev.inboxbridge.dto.SourceDiagnosticsView diagnostics) {
        RuntimeEmailAccount runtimeAccount = runtimeAccountForView(emailAccount, ownerUsername, destinationTarget);
        PollingSettingsService.EffectivePollingSettings effectiveSettings = sourcePollingSettingsService.effectiveSettingsFor(runtimeAccount);
        AdminPollEventSummary lastEvent = sourcePollEventService.latestForSource(emailAccount.emailAccountId).orElse(null);
        dev.inboxbridge.dto.SourcePollingStateView sanitizedPollingState = sanitizePollingState(emailAccount, pollingState);
        return new UserEmailAccountView(
                emailAccount.emailAccountId,
                emailAccount.enabled,
                effectiveSettings.pollEnabled(),
                effectiveSettings.pollIntervalText(),
                effectiveSettings.fetchWindow(),
                emailAccount.protocol.name(),
                emailAccount.host,
                emailAccount.port,
                emailAccount.tls,
                emailAccount.authMethod.name(),
                emailAccount.oauthProvider.name(),
                emailAccount.username,
                emailAccount.passwordCiphertext != null,
                hasEffectiveOAuthRefreshToken(emailAccount),
                emailAccount.folderName == null ? "INBOX" : emailAccount.folderName,
                emailAccount.unreadOnly,
                (emailAccount.fetchMode == null ? SourceFetchMode.POLLING : emailAccount.fetchMode).name(),
                emailAccount.customLabel == null ? "" : emailAccount.customLabel,
                emailAccount.folderLabelMappings == null ? "" : emailAccount.folderLabelMappings,
                storedSpamJunkStrategy(emailAccount).name(),
                emailAccount.spamJunkSourceFolder == null ? "" : emailAccount.spamJunkSourceFolder,
                emailAccount.markReadAfterPoll,
                storedPostPollAction(emailAccount).name(),
                emailAccount.postPollTargetFolder == null ? "" : emailAccount.postPollTargetFolder,
                tokenStorageMode(emailAccount),
                importStats.totalImported(),
                importStats.lastImportedAt(),
                sanitizeLastEvent(emailAccount, lastEvent),
                sanitizedPollingState,
                diagnostics);
    }

    private RuntimeEmailAccount runtimeAccountForView(
            UserEmailAccount emailAccount,
            String ownerUsername,
            MailDestinationTarget destinationTarget) {
        return new RuntimeEmailAccount(
                emailAccount.emailAccountId,
                "USER",
                emailAccount.userId,
                ownerUsername,
                emailAccount.enabled,
                emailAccount.protocol,
                emailAccount.host,
                emailAccount.port,
                emailAccount.tls,
                emailAccount.authMethod,
                emailAccount.oauthProvider,
                emailAccount.username,
                decryptPassword(emailAccount),
                decryptRefreshToken(emailAccount),
                Optional.ofNullable(emailAccount.folderName),
                emailAccount.unreadOnly,
                emailAccount.fetchMode == null ? SourceFetchMode.POLLING : emailAccount.fetchMode,
                Optional.ofNullable(emailAccount.customLabel),
                Optional.ofNullable(emailAccount.folderLabelMappings),
                storedSpamJunkStrategy(emailAccount),
                Optional.ofNullable(emailAccount.spamJunkSourceFolder),
                storedPostPollSettings(emailAccount),
                destinationTarget);
    }

    private dev.inboxbridge.dto.SourcePollingStateView sourcePollEventState(String emailAccountId) {
        return sourcePollingStateService.viewForSource(emailAccountId).orElse(null);
    }

    private Map<String, ImportStats> importStatsBySource() {
        Map<String, ImportStats> importStatsBySource = new HashMap<>();
        for (Object[] row : importedMessageRepository.summarizeBySource()) {
            importStatsBySource.put(
                    (String) row[0],
                    new ImportStats(((Long) row[1]).longValue(), (Instant) row[2]));
        }
        return importStatsBySource;
    }

    private String tokenStorageMode(UserEmailAccount emailAccount) {
        if (emailAccount.authMethod == InboxBridgeConfig.AuthMethod.PASSWORD) {
            return "PASSWORD";
        }
        if (emailAccount.oauthProvider == InboxBridgeConfig.OAuthProvider.NONE) {
            return "NOT_CONFIGURED";
        }
        return hasEffectiveOAuthRefreshToken(emailAccount) ? "DATABASE" : "NOT_CONFIGURED";
    }

    private boolean hasEffectiveOAuthRefreshToken(UserEmailAccount emailAccount) {
        return emailAccount.oauthRefreshTokenCiphertext != null
                || fallbackStoredRefreshToken(emailAccount).filter(token -> !token.isBlank()).isPresent();
    }

    private Optional<String> fallbackStoredRefreshToken(UserEmailAccount emailAccount) {
        return switch (emailAccount.oauthProvider) {
            case MICROSOFT -> fallbackMicrosoftRefreshToken(emailAccount);
            case GOOGLE -> fallbackGoogleRefreshToken(emailAccount);
            default -> Optional.empty();
        };
    }

    private Optional<String> fallbackMicrosoftRefreshToken(UserEmailAccount emailAccount) {
        if (emailAccount.oauthProvider != InboxBridgeConfig.OAuthProvider.MICROSOFT || !oAuthCredentialService.secureStorageConfigured()) {
            return Optional.empty();
        }
        return oAuthCredentialService.findMicrosoftCredential(SourceGrant.subject(emailAccount))
                .map(OAuthCredentialService.StoredOAuthCredential::refreshToken)
                .filter(token -> token != null && !token.isBlank());
    }

    private Optional<String> fallbackGoogleRefreshToken(UserEmailAccount emailAccount) {
        if (emailAccount.oauthProvider != InboxBridgeConfig.OAuthProvider.GOOGLE || !oAuthCredentialService.secureStorageConfigured()) {
            return Optional.empty();
        }
        return oAuthCredentialService.findGoogleCredential(SourceGrant.subject(emailAccount))
                .map(OAuthCredentialService.StoredOAuthCredential::refreshToken)
                .filter(token -> token != null && !token.isBlank());
    }

    private AdminPollEventSummary sanitizeLastEvent(UserEmailAccount emailAccount, AdminPollEventSummary lastEvent) {
        if (lastEvent == null || !"ERROR".equals(lastEvent.status()) || lastEvent.error() == null) {
            return lastEvent;
        }
        if (lastEvent.error().contains("configured for OAuth2 but has no refresh token")) {
            OAuthCredentialService.StoredOAuthCredential credential = oAuthCredentialService.findMicrosoftCredential(SourceGrant.subject(emailAccount)).orElse(null);
            if (credential != null && credential.updatedAt() != null && lastEvent.finishedAt() != null
                    && credential.updatedAt().isAfter(lastEvent.finishedAt())) {
                return null;
            }
        }
        if (shouldReplaceWithRevokedGmailMessage(emailAccount.userId, lastEvent.error(), lastEvent.finishedAt())) {
            return new AdminPollEventSummary(
                    lastEvent.sourceId(),
                    lastEvent.trigger(),
                    lastEvent.status(),
                    lastEvent.startedAt(),
                    lastEvent.finishedAt(),
                    lastEvent.fetched(),
                    lastEvent.imported(),
                    lastEvent.importedBytes(),
                    lastEvent.duplicates(),
                    lastEvent.spamJunkMessageCount(),
                    lastEvent.actorUsername(),
                    lastEvent.executionSurface(),
                    sourcePrefixedRevokedGmailAccessMessage(emailAccount.emailAccountId),
                    lastEvent.failureCategory(),
                    lastEvent.cooldownBackoffMillis(),
                    lastEvent.cooldownUntil(),
                    lastEvent.sourceThrottleWaitMillis(),
                    lastEvent.sourceThrottleMultiplierAfter(),
                    lastEvent.sourceThrottleNextAllowedAt(),
                    lastEvent.destinationThrottleWaitMillis(),
                    lastEvent.destinationThrottleMultiplierAfter(),
                    lastEvent.destinationThrottleNextAllowedAt());
        }
        return lastEvent;
    }

    private dev.inboxbridge.dto.SourcePollingStateView sanitizePollingState(
            UserEmailAccount emailAccount,
            dev.inboxbridge.dto.SourcePollingStateView pollingState) {
        if (pollingState == null) {
            return null;
        }
        if (!shouldReplaceWithRevokedGmailMessage(emailAccount.userId, pollingState.lastFailureReason(), pollingState.lastFailureAt())) {
            return pollingState;
        }
        return new dev.inboxbridge.dto.SourcePollingStateView(
                pollingState.nextPollAt(),
                pollingState.cooldownUntil(),
                pollingState.consecutiveFailures(),
                sourcePrefixedRevokedGmailAccessMessage(emailAccount.emailAccountId),
                pollingState.lastFailureAt(),
                pollingState.lastSuccessAt());
    }

    private boolean shouldReplaceWithRevokedGmailMessage(Long userId, String errorMessage, Instant referenceTime) {
        if (userId == null || errorMessage == null || !looksLikeRevokedOrStaleGmailAccessError(errorMessage)) {
            return false;
        }
        if (gmailAccountCurrentlyLinked(userId)) {
            return false;
        }
        Instant gmailConfigUpdatedAt = userGmailConfigRepository.findByUserId(userId)
                .map(config -> config.updatedAt)
                .orElse(null);
        return referenceTime == null
                || gmailConfigUpdatedAt == null
                || !gmailConfigUpdatedAt.isBefore(referenceTime);
    }

    private boolean gmailAccountCurrentlyLinked(Long userId) {
        boolean storedRefreshToken = userGmailConfigRepository.findByUserId(userId)
                .map(config -> config.refreshTokenCiphertext != null && config.refreshTokenNonce != null)
                .orElse(false);
        if (storedRefreshToken) {
            return true;
        }
        return oAuthCredentialService.findGoogleCredential("user-gmail:" + userId)
                .map(credential -> credential.refreshToken() != null && !credential.refreshToken().isBlank())
                .orElse(false);
    }

    private boolean looksLikeRevokedOrStaleGmailAccessError(String errorMessage) {
        return errorMessage.contains("Failed to list Gmail labels: 401")
                || errorMessage.contains("Failed to import Gmail message: 401")
                || errorMessage.contains("Invalid authentication credentials")
                || errorMessage.contains("no longer grants InboxBridge access");
    }

    private String sourcePrefixedRevokedGmailAccessMessage(String emailAccountId) {
        return "Source " + emailAccountId + " failed: " + REVOKED_GMAIL_ACCESS_MESSAGE;
    }

    private InboxBridgeConfig.Protocol parseProtocol(String value) {
        return value == null || value.isBlank() ? InboxBridgeConfig.Protocol.IMAP : InboxBridgeConfig.Protocol.valueOf(value.toUpperCase());
    }

    private InboxBridgeConfig.AuthMethod parseAuthMethod(String value) {
        return value == null || value.isBlank() ? InboxBridgeConfig.AuthMethod.PASSWORD : InboxBridgeConfig.AuthMethod.valueOf(value.toUpperCase());
    }

    private InboxBridgeConfig.OAuthProvider parseOAuthProvider(String value) {
        return value == null || value.isBlank() ? InboxBridgeConfig.OAuthProvider.NONE : InboxBridgeConfig.OAuthProvider.valueOf(value.toUpperCase());
    }

    private SourcePostPollSettings resolvePostPollSettings(
            InboxBridgeConfig.Protocol protocol,
            Boolean markReadAfterPoll,
            String postPollAction,
            String postPollTargetFolder) {
        SourcePostPollAction action = parsePostPollAction(postPollAction);
        boolean markAsRead = markReadAfterPoll != null && markReadAfterPoll;
        String targetFolder = blankToNull(postPollTargetFolder);
        if (protocol != InboxBridgeConfig.Protocol.IMAP) {
            if (markAsRead || action != SourcePostPollAction.NONE || targetFolder != null) {
                throw new IllegalArgumentException("Source-side message actions are only supported for IMAP accounts");
            }
            return SourcePostPollSettings.none();
        }
        if (action == SourcePostPollAction.MOVE && targetFolder == null) {
            throw new IllegalArgumentException("A target folder is required when moving source messages after polling");
        }
        if (action != SourcePostPollAction.MOVE && targetFolder != null) {
            throw new IllegalArgumentException("A target folder can only be set when the post-poll action is Move");
        }
        return new SourcePostPollSettings(markAsRead, action, Optional.ofNullable(targetFolder));
    }

    private SourcePostPollAction parsePostPollAction(String value) {
        return value == null || value.isBlank()
                ? SourcePostPollAction.NONE
                : SourcePostPollAction.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }

    private void notifySourceMailboxConfigurationChanged(String sourceId) {
        if (sourceMailboxConfigurationChangedEvent != null && sourceId != null && !sourceId.isBlank()) {
            sourceMailboxConfigurationChangedEvent.fire(new SourceMailboxConfigurationChanged(sourceId));
        }
    }

    private SourcePostPollSettings storedPostPollSettings(UserEmailAccount emailAccount) {
        return new SourcePostPollSettings(
                emailAccount.markReadAfterPoll,
                storedPostPollAction(emailAccount),
                Optional.ofNullable(emailAccount.postPollTargetFolder));
    }

    private SourcePostPollAction storedPostPollAction(UserEmailAccount emailAccount) {
        return emailAccount.postPollAction == null ? SourcePostPollAction.NONE : emailAccount.postPollAction;
    }

    private SourceSpamJunkStrategy storedSpamJunkStrategy(UserEmailAccount emailAccount) {
        return emailAccount.spamJunkStrategy == null ? SourceSpamJunkStrategy.IGNORE : emailAccount.spamJunkStrategy;
    }

    private SourceSpamJunkStrategy parseSpamJunkStrategy(
            InboxBridgeConfig.Protocol protocol,
            String requestedStrategy,
            String requestedSpamJunkFolder) {
        SourceSpamJunkStrategy strategy;
        try {
            strategy = SourceSpamJunkStrategy.from(requestedStrategy);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Unknown spam/junk strategy");
        }
        if (protocol != InboxBridgeConfig.Protocol.IMAP && strategy != SourceSpamJunkStrategy.IGNORE) {
            throw new IllegalArgumentException("Spam/junk folder import is only supported for IMAP accounts");
        }
        if (strategy.importsSpamJunk() && blankToNull(requestedSpamJunkFolder) == null) {
            throw new IllegalArgumentException("At least one spam/junk source folder is required when importing spam or junk messages");
        }
        return strategy;
    }

    private void validateSpamJunkSettings(RuntimeEmailAccount candidate) {
        if (!candidate.spamJunkStrategy().importsSpamJunk()) {
            return;
        }
        if (candidate.folder().isPresent()
                && candidate.spamJunkSourceFolders().stream().anyMatch(spamFolder ->
                        candidate.folder().stream().anyMatch(folder ->
                                dev.inboxbridge.domain.MailboxFolderRoleDetector.sameFolder(folder, spamFolder)))) {
            throw new IllegalArgumentException("The primary source folders and spam/junk source folders must be different");
        }
    }

    private SourceFetchMode resolveFetchMode(InboxBridgeConfig.Protocol protocol, String requestedMode) {
        SourceFetchMode mode = parseFetchMode(requestedMode);
        if (protocol != InboxBridgeConfig.Protocol.IMAP) {
            return SourceFetchMode.POLLING;
        }
        return mode;
    }

    private SourceFetchMode parseFetchMode(String requestedMode) {
        if (requestedMode == null || requestedMode.isBlank()) {
            return SourceFetchMode.POLLING;
        }
        try {
            return SourceFetchMode.valueOf(requestedMode.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Unknown source fetch mode");
        }
    }

    private int defaultPort(InboxBridgeConfig.Protocol protocol) {
        return protocol == InboxBridgeConfig.Protocol.IMAP ? 993 : 995;
    }

    private boolean requiresMicrosoftOAuth(String host) {
        String normalizedHost = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        return "outlook.office365.com".equals(normalizedHost)
                || "imap-mail.outlook.com".equals(normalizedHost)
                || "pop-mail.outlook.com".equals(normalizedHost);
    }

    private UserEmailAccount resolveExistingBridge(AppUser user, UpdateUserEmailAccountRequest request) {
        String originalEmailAccountId = blankToNull(request.originalEmailAccountId());
        if (originalEmailAccountId == null) {
            return null;
        }
        return repository.findByEmailAccountId(originalEmailAccountId)
                .filter(existing -> existing.userId.equals(user.id))
                .orElseThrow(() -> new IllegalArgumentException("Unknown mail fetcher id"));
    }

    private String resolvePassword(UserEmailAccount existing, InboxBridgeConfig.AuthMethod authMethod, String password) {
        if (authMethod != InboxBridgeConfig.AuthMethod.PASSWORD) {
            return "";
        }
        if (password != null && !password.isBlank()) {
            return password;
        }
        if (existing != null) {
            String stored = decryptPassword(existing);
            if (!stored.isBlank()) {
                return stored;
            }
        }
        throw new IllegalArgumentException("Password is required");
    }

    private String resolveRefreshToken(
            UserEmailAccount existing,
            InboxBridgeConfig.AuthMethod authMethod,
            InboxBridgeConfig.OAuthProvider oauthProvider,
            String oauthRefreshToken) {
        if (authMethod != InboxBridgeConfig.AuthMethod.OAUTH2 || oauthProvider == InboxBridgeConfig.OAuthProvider.NONE) {
            return "";
        }
        if (oauthRefreshToken != null && !oauthRefreshToken.isBlank()) {
            return oauthRefreshToken;
        }
        if (existing != null) {
            String stored = decryptRefreshToken(existing);
            if (!stored.isBlank()) {
                return stored;
            }
        }
        throw new IllegalArgumentException("OAuth refresh token is required or connect provider OAuth first");
    }

    private String resolvePersistableRefreshToken(
            UserEmailAccount existing,
            InboxBridgeConfig.AuthMethod authMethod,
            InboxBridgeConfig.OAuthProvider oauthProvider,
            String oauthRefreshToken) {
        if (authMethod != InboxBridgeConfig.AuthMethod.OAUTH2 || oauthProvider == InboxBridgeConfig.OAuthProvider.NONE) {
            return "";
        }
        if (oauthRefreshToken != null && !oauthRefreshToken.isBlank()) {
            return oauthRefreshToken;
        }
        if (existing != null) {
            String stored = decryptRefreshToken(existing);
            if (!stored.isBlank()) {
                return stored;
            }
        }
        return "";
    }

    private String requireNonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required");
        }
        return value.trim();
    }

    private void enforceUniqueSourceMailbox(Long userId, UserEmailAccount editedAccount, RuntimeEmailAccount candidate) {
        for (UserEmailAccount existingAccount : repository.listByUserId(userId)) {
            if (editedAccount.id != null && editedAccount.id.equals(existingAccount.id)) {
                continue;
            }
            if (matchesSameSourceMailbox(existingAccount, candidate)) {
                throw new IllegalArgumentException(DUPLICATE_SOURCE_MAILBOX_MESSAGE);
            }
        }
    }

    private boolean matchesSameSourceMailbox(UserEmailAccount existingAccount, RuntimeEmailAccount candidate) {
        if (existingAccount.authMethod != candidate.authMethod()
                || existingAccount.protocol != candidate.protocol()
                || existingAccount.port != candidate.port()
                || !normalized(existingAccount.host).equals(normalized(candidate.host()))
                || !normalized(existingAccount.username).equals(normalized(candidate.username()))) {
            return false;
        }
        if (candidate.authMethod() == InboxBridgeConfig.AuthMethod.PASSWORD) {
            return decryptPassword(existingAccount).equals(candidate.password());
        }
        if (existingAccount.oauthProvider != candidate.oauthProvider()) {
            return false;
        }
        String existingRefreshToken = decryptRefreshToken(existingAccount);
        String candidateRefreshToken = candidate.oauthRefreshToken();
        if (!existingRefreshToken.isBlank() || !candidateRefreshToken.isBlank()) {
            return existingRefreshToken.equals(candidateRefreshToken);
        }
        return true;
    }

    private void enforceSourceTransportSecurity(RuntimeEmailAccount candidate) {
        if (candidate == null || candidate.tls()) {
            return;
        }
        sourceTransportSecurityService.detectRecommendedTlsPort(candidate.protocol(), candidate.host(), candidate.port())
                .ifPresent(securePort -> {
                    throw new IllegalArgumentException(
                            sourceTransportSecurityService.insecureConnectionMessage(candidate.protocol(), securePort));
                });
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String normalized(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private record ImportStats(long totalImported, Instant lastImportedAt) {
        private static final ImportStats EMPTY = new ImportStats(0, null);
    }
}
